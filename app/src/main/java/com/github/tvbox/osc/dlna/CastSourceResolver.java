package com.github.tvbox.osc.dlna;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.server.RemoteServer;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Resolves raw episode links on a worker before sending them to a renderer. */
public final class CastSourceResolver {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    // Probe work must not queue behind slow spider/player resolution jobs. A separate small
    // pool lets fallback candidates be checked promptly without blocking the active cast path.
    private static final ExecutorService PROBE_EXECUTOR = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final OkHttpClient PROBE_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();

    private CastSourceResolver() { }

    public interface Callback {
        void onResolved(String url, HashMap<String, String> headers, String error);
    }

    public interface ProbeCallback {
        void onProbed(boolean accessible, String detail);
    }

    /**
     * Rewrites this app's loopback RemoteServer URL to the LAN address that a DLNA/TVBox
     * receiver can actually reach. A receiver's 127.0.0.1 is the receiver itself, not MBox.
     * Other loopback services (for example the video-cache server bound only to 127.0.0.1)
     * are rejected instead of sending an unusable URL to the renderer.
     */
    public static String makeRendererReachableUrl(Context context, String url) {
        return makeRendererReachableUrl(context, url, null);
    }

    public static String makeRendererReachableUrl(Context context, String url, CastDevice receiver) {
        if (TextUtils.isEmpty(url)) return null;
        final String value = url.trim();
        try {
            java.net.URI uri = new java.net.URI(value);
            String host = uri.getHost();
            if (TextUtils.isEmpty(host)) return null;
            boolean loopbackHost = isLoopbackHost(host);
            boolean localDeviceHost = isAssignedToThisDevice(host);
            if (!loopbackHost && !localDeviceHost) return value;

            // Only RemoteServer is intentionally exposed on the LAN. A loopback/local-IP
            // URL for any other local service (e.g. a private cache server) must never be
            // handed to a renderer as though it were remotely reachable.
            if (uri.getPort() != RemoteServer.serverPort) {
                LOG.i("cast URL rejected: local-only service is not the LAN-exposed RemoteServer port="
                        + uri.getPort() + " host=" + host);
                return null;
            }
            if (context == null) return null;
            String lanIp = findLanIpv4(context.getApplicationContext(), receiver);
            if (TextUtils.isEmpty(lanIp) || "0.0.0.0".equals(lanIp)
                    || lanIp.startsWith("127.") || "::1".equals(lanIp)) {
                LOG.i("cast URL rejected: no usable LAN address for RemoteServer");
                return null;
            }
            if (host.equalsIgnoreCase(lanIp)) {
                LOG.i("cast URL already uses renderer-reachable local interface=" + lanIp);
                return value;
            }

            int schemeEnd = value.indexOf("://");
            if (schemeEnd < 0) return null;
            int authorityStart = schemeEnd + 3;
            int authorityEnd = value.length();
            for (int i = authorityStart; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    authorityEnd = i;
                    break;
                }
            }
            String authority = value.substring(authorityStart, authorityEnd);
            int userInfoEnd = authority.lastIndexOf('@');
            String userInfo = userInfoEnd >= 0 ? authority.substring(0, userInfoEnd + 1) : "";
            String portSuffix = ":" + uri.getPort();
            String rewritten = value.substring(0, authorityStart) + userInfo + lanIp + portSuffix
                    + value.substring(authorityEnd);
            LOG.i("cast URL loopback rewritten to LAN RemoteServer=" + lanIp + ":" + uri.getPort());
            return rewritten;
        } catch (Throwable error) {
            LOG.i("cast URL parse/rewrite failed; refusing possible loopback URL: "
                    + error.getClass().getSimpleName());
            return null;
        }
    }

    private static String findLanIpv4(Context context, CastDevice receiver) {
        // Cling records the exact local interface that received the renderer's SSDP response.
        // Prefer it: Wi-Fi Direct, Ethernet and ordinary Wi-Fi can all be active together.
        if (receiver != null && isUsableLanIpv4(receiver.getLocalAddress())) {
            LOG.i("cast URL uses renderer discovery interface " + receiver.getLocalAddress());
            return receiver.getLocalAddress();
        }

        String receiverHost = null;
        if (receiver != null && receiver.getType() == CastDevice.TYPE_TVBOX) {
            try {
                String id = receiver.getId();
                java.net.URI deviceUri = new java.net.URI(id != null && id.contains("://") ? id : "http://" + id);
                receiverHost = deviceUri.getHost();
            } catch (Throwable ignored) { }
        }
        try {
            java.util.Enumeration<java.net.NetworkInterface> interfaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                java.net.NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback()) continue;
                for (java.net.InterfaceAddress iface : network.getInterfaceAddresses()) {
                    java.net.InetAddress address = iface.getAddress();
                    if (!(address instanceof java.net.Inet4Address) || address.isLoopbackAddress()
                            || address.isLinkLocalAddress()) continue;
                    String ip = address.getHostAddress();
                    if (!isUsableLanIpv4(ip)) continue;
                    if (!TextUtils.isEmpty(receiverHost) && isSameSubnet(address,
                            iface.getNetworkPrefixLength(), receiverHost)) {
                        LOG.i("cast URL selected same-subnet interface " + ip + " for receiver " + receiverHost);
                        return ip;
                    }
                }
            }
        } catch (Throwable error) {
            LOG.i("network interface LAN IP lookup failed: " + error.getClass().getSimpleName());
        }
        try {
            String candidate = RemoteServer.getLocalIPAddress(context);
            if (isUsableLanIpv4(candidate)) {
                LOG.i("cast URL fallback LAN address=" + candidate);
                return candidate;
            }
        } catch (Throwable error) {
            LOG.i("RemoteServer LAN IP lookup failed: " + error.getClass().getSimpleName());
        }
        return null;
    }

    private static boolean isSameSubnet(java.net.InetAddress local, short prefix, String remoteHost) {
        try {
            java.net.InetAddress remote = java.net.InetAddress.getByName(remoteHost);
            if (!(remote instanceof java.net.Inet4Address)) return false;
            byte[] localBytes = local.getAddress();
            byte[] remoteBytes = remote.getAddress();
            int bits = Math.max(0, Math.min(32, prefix));
            for (int i = 0; i < 4; i++) {
                int mask = bits >= 8 ? 255 : bits <= 0 ? 0 : (0xFF << (8 - bits)) & 0xFF;
                if (((localBytes[i] & 0xFF) & mask) != ((remoteBytes[i] & 0xFF) & mask)) return false;
                bits -= 8;
            }
            return true;
        } catch (Throwable ignored) { return false; }
    }

    private static boolean isUsableLanIpv4(String ip) {
        if (TextUtils.isEmpty(ip) || "0.0.0.0".equals(ip) || ip.startsWith("127.")) return false;
        try { return java.net.InetAddress.getByName(ip) instanceof java.net.Inet4Address; }
        catch (Throwable ignored) { return false; }
    }

    private static boolean isAssignedToThisDevice(String host) {
        try {
            java.net.InetAddress address = java.net.InetAddress.getByName(host);
            return java.net.NetworkInterface.getByInetAddress(address) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isLoopbackHost(String host) {
        String value = host.toLowerCase(java.util.Locale.ROOT);
        return "localhost".equals(value) || "::1".equals(value) || "0.0.0.0".equals(value)
                || value.startsWith("127.");
    }

    /**
     * Validate a resolved next-episode URL without replacing the current renderer stream.
     * A one-byte Range GET verifies that the endpoint is actually reachable and returns media;
     * it avoids downloading/buffering the episode on the phone.
     */
    public static void probeResolvedUrl(final String url, final HashMap<String, String> headers,
                                        final ProbeCallback callback) {
        if (callback == null) return;
        PROBE_EXECUTOR.execute(new Runnable() {
            @Override public void run() {
                boolean accessible = false;
                String detail = "empty url";
                try {
                    if (!isHttpOrDataUrl(url)) {
                        detail = "not an HTTP media URL";
                    } else if (url.trim().toLowerCase(java.util.Locale.ROOT).startsWith("data:")) {
                        accessible = true;
                        detail = "inline data URL";
                    } else if (isHlsPlaylistUrl(url)) {
                        // Do not fetch the dynamic HLS gateway twice. Some gateways issue a
                        // one-use playback token or return different content on each request.
                        // The verifier fetches the manifest once and then probes its first real
                        // EXTINF media segment through the same LAN proxy.
                        HlsProbeResult hls = verifyHlsManifestAndFirstSegment(url, headers, 0);
                        accessible = hls.accessible;
                        detail = hls.detail;
                    } else if (isDashManifestUrl(url)) {
                        Request.Builder request = new Request.Builder().url(url).get()
                                .header("Range", "bytes=0-16383")
                                .header("X-MBox-Cast-Probe", "1");
                        applyHeaders(request, headers);
                        Response response = null;
                        try {
                            response = PROBE_CLIENT.newCall(request.build()).execute();
                            int code = response.code();
                            if (!response.isSuccessful() || response.body() == null) {
                                detail = "DASH HTTP " + code;
                            } else {
                                String text = new String(readAtMost(response.body().byteStream(), 16384), "UTF-8");
                                accessible = text.contains("<MPD") || text.contains(":MPD");
                                detail = "DASH HTTP " + code + (accessible
                                        ? ", manifest verified" : ", response is not a DASH manifest");
                            }
                        } finally {
                            if (response != null) response.close();
                        }
                    } else {
                        Request.Builder request = new Request.Builder().url(url).get()
                                .header("Range", "bytes=0-8191")
                                .header("X-MBox-Cast-Probe", "1");
                        applyHeaders(request, headers);
                        Response response = null;
                        try {
                            response = PROBE_CLIENT.newCall(request.build()).execute();
                            int code = response.code();
                            String contentType = response.header("Content-Type", "").toLowerCase(java.util.Locale.ROOT);
                            if (!response.isSuccessful() || response.body() == null) {
                                detail = "HTTP " + code;
                            } else {
                                byte[] sample = readAtMost(response.body().byteStream(), 8192);
                                boolean looksLikeHtml = contentType.contains("text/html")
                                        || contentType.contains("application/json")
                                        || startsWithHtmlOrJson(sample);
                                accessible = sample.length > 0 && !looksLikeHtml
                                        && !contentType.startsWith("text/plain");
                                detail = "HTTP " + code + (accessible
                                        ? ", media bytes received=" + sample.length
                                        : ", response is not media (" + contentType + ")");
                            }
                        } finally {
                            if (response != null) response.close();
                        }
                    }
                } catch (Throwable error) {
                    detail = error.getClass().getSimpleName() + ": "
                            + (error.getMessage() == null ? "probe failed" : error.getMessage());
                }
                final boolean result = accessible;
                final String resultDetail = detail;
                LOG.i("cast-source-probe url=" + safeLogUrl(url) + " accessible=" + result
                        + " detail=" + resultDetail);
                MAIN.post(new Runnable() {
                    @Override public void run() { callback.onProbed(result, resultDetail); }
                });
            }
        });
    }

    private static boolean startsWithHtmlOrJson(byte[] sample) {
        if (sample == null || sample.length == 0) return false;
        int index = 0;
        while (index < sample.length && (sample[index] == ' ' || sample[index] == '\r'
                || sample[index] == '\n' || sample[index] == '\t')) index++;
        if (index >= sample.length) return false;
        return sample[index] == '<' || sample[index] == '{' || sample[index] == '[';
    }

    private static String safeLogUrl(String value) {
        try {
            java.net.URI uri = new java.net.URI(value);
            return uri.getScheme() + "://" + uri.getHost()
                    + (uri.getPort() > 0 ? ":" + uri.getPort() : "")
                    + (uri.getPath() == null ? "" : uri.getPath());
        } catch (Throwable ignored) { return "<invalid-url>"; }
    }

    private static class HlsProbeResult {
        final boolean accessible;
        final String detail;
        HlsProbeResult(boolean accessible, String detail) {
            this.accessible = accessible;
            this.detail = detail == null ? "" : detail;
        }
    }

    /** Verify a manifest and one actual media segment; do not mistake a reachable playlist for playable media. */
    private static HlsProbeResult verifyHlsManifestAndFirstSegment(String manifestUrl,
                                                                    HashMap<String, String> headers,
                                                                    int depth) {
        if (depth > 3) return new HlsProbeResult(false, "HLS variant nesting exceeds limit");
        Response response = null;
        try {
            Request.Builder builder = new Request.Builder().url(manifestUrl).get()
                    .header("Range", "bytes=0-65535")
                    .header("X-MBox-Cast-Probe", "1");
            applyHeaders(builder, headers);
            response = PROBE_CLIENT.newCall(builder.build()).execute();
            if (!response.isSuccessful() || response.body() == null) {
                return new HlsProbeResult(false, "HLS manifest HTTP " + response.code());
            }
            byte[] body = readAtMost(response.body().byteStream(), 65536);
            String text = new String(body, "UTF-8");
            if (!text.trim().startsWith("#EXTM3U")) {
                return new HlsProbeResult(false, "HTTP " + response.code()
                        + ", response is not #EXTM3U (" + response.header("Content-Type", "unknown") + ")");
            }

            String[] lines = text.split("\r?\n");
            boolean expectingVariant = false;
            boolean expectingSegment = false;
            String variantUri = null;
            String mediaUri = null;
            for (String rawLine : lines) {
                String line = rawLine == null ? "" : rawLine.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    expectingVariant = true;
                    expectingSegment = false;
                    continue;
                }
                if (line.startsWith("#EXTINF")) {
                    expectingSegment = true;
                    continue;
                }
                // Ignore URI attributes in #EXT-X-MEDIA, #EXT-X-I-FRAME-STREAM-INF and
                // #EXT-X-IMAGE-STREAM-INF. Those commonly point to audio tracks or poster
                // images, not the video stream the receiver needs to play.
                if (line.startsWith("#")) continue;
                if (expectingVariant) {
                    if (!isHlsImageUri(line)) {
                        variantUri = line;
                        break;
                    }
                    expectingVariant = false;
                }
                if (expectingSegment && !isHlsImageUri(line)) {
                    mediaUri = line;
                    break;
                }
                // Some non-standard master playlists omit EXTINF but list child playlists.
                if (!expectingSegment && isLikelyPlaylistUri(line)) {
                    variantUri = line;
                    break;
                }
            }

            if (variantUri != null) {
                String child = resolvePlaylistUri(manifestUrl, variantUri);
                LOG.i("cast HLS variant selected depth=" + depth + " child=" + safeLogUrl(child));
                return verifyHlsManifestAndFirstSegment(child, headers, depth + 1);
            }
            if (mediaUri == null) {
                return new HlsProbeResult(false, "HLS manifest has no EXTINF video segment (image/audio URI skipped)");
            }
            String segmentUrl = resolvePlaylistUri(manifestUrl, mediaUri);
            LOG.i("cast HLS first media segment=" + safeLogUrl(segmentUrl));
            return probeFirstMediaSegment(segmentUrl, headers);
        } catch (Throwable error) {
            return new HlsProbeResult(false, "HLS probe " + error.getClass().getSimpleName()
                    + ": " + (error.getMessage() == null ? "failed" : error.getMessage()));
        } finally {
            if (response != null) response.close();
        }
    }

    private static boolean isHlsImageUri(String value) {
        if (TextUtils.isEmpty(value)) return false;
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        int query = lower.indexOf('?');
        if (query >= 0) lower = lower.substring(0, query);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".vtt");
    }

    private static boolean isLikelyPlaylistUri(String value) {
        if (TextUtils.isEmpty(value)) return false;
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".m3u8") || lower.contains("getm3u8") || lower.contains("do=m3u8");
    }

    private static String resolvePlaylistUri(String baseUrl, String relative) throws Exception {
        java.net.URI base = new java.net.URI(baseUrl);
        java.net.URI resolved = base.resolve(relative);
        return resolved.toString();
    }

    private static HlsProbeResult probeFirstMediaSegment(String segmentUrl, HashMap<String, String> headers) {
        Response response = null;
        try {
            Request.Builder builder = new Request.Builder().url(segmentUrl).get()
                    .header("Range", "bytes=0-1023")
                    .header("X-MBox-Cast-Probe", "1");
            applyHeaders(builder, headers);
            response = PROBE_CLIENT.newCall(builder.build()).execute();
            int code = response.code();
            if (!response.isSuccessful() || response.body() == null) {
                return new HlsProbeResult(false, "first HLS segment HTTP " + code);
            }
            byte[] sample = readAtMost(response.body().byteStream(), 1024);
            if (sample.length == 0) return new HlsProbeResult(false, "first HLS segment is empty");
            return new HlsProbeResult(true, "HLS manifest and first segment verified (" + sample.length + " bytes)");
        } catch (Throwable error) {
            return new HlsProbeResult(false, "first segment probe " + error.getClass().getSimpleName());
        } finally {
            if (response != null) response.close();
        }
    }

    private static byte[] readAtMost(java.io.InputStream input, int limit) throws java.io.IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int total = 0;
        int count;
        while (total < limit && (count = input.read(buffer, 0, Math.min(buffer.length, limit - total))) >= 0) {
            if (count == 0) continue;
            output.write(buffer, 0, count);
            total += count;
        }
        return output.toByteArray();
    }

    private static boolean isHlsPlaylistUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        // Some API gateways expose a dynamic endpoint such as /m3u8/getM3u8?url=...m3u8
        // without a literal .m3u8 suffix on the request path.
        return lower.contains("m3u8") || lower.contains("do=m3u8");
    }

    private static boolean isDashManifestUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.contains(".mpd") || lower.contains("do=mpd");
    }

    private static void applyHeaders(Request.Builder builder, HashMap<String, String> headers) {
        if (headers == null) return;
        for (java.util.Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getKey().trim().isEmpty() || entry.getValue() == null) continue;
            try {
                String key = "ua".equalsIgnoreCase(entry.getKey()) ? "User-Agent" : entry.getKey();
                builder.header(key, entry.getValue());
            } catch (Throwable ignored) { }
        }
    }

    public static void resolve(final CastSource source, final Callback callback) {
        if (source == null || callback == null) return;
        EXECUTOR.execute(new Runnable() {
            @Override public void run() {
                String resolvedUrl = null;
                HashMap<String, String> headers = source.getHeaders();
                String error = null;
                try {
                    String rawUrl = stripMarkedHeaders(source.getUrl(), headers);
                    if (!source.needsResolution()) {
                        // 当前正在播放的地址已经由 MBox 播放链路解析成功，不要求 URL 必须带文件扩展名。
                        resolvedUrl = isHttpOrDataUrl(rawUrl) ? rawUrl : null;
                        if (resolvedUrl == null) error = "当前播放地址不是可直接投屏的网络媒体地址";
                    } else {
                        SourceBean bean = ApiConfig.get().getSource(source.getSourceKey());
                        if (bean == null) {
                            error = "来源已不存在";
                        } else if (bean.getType() == 3) {
                            Spider spider = ApiConfig.get().getCSP(bean);
                            if (spider == null) throw new IllegalStateException("Spider 初始化失败");
                            String json = spider.playerContent(source.getPlayFlag(), rawUrl, ApiConfig.get().getVipParseFlags());
                            JSONObject result = new JSONObject(json == null ? "{}" : json);
                            JSONObject data = result.optJSONObject("data");
                            if (data != null) result = data;
                            String candidate = result.optString("url", "");
                            int parse = result.optInt("parse", 0);
                            if (candidate.startsWith("video://")) {
                                candidate = candidate.substring(8);
                                parse = 1;
                            } else if (candidate.startsWith("proxy://")) {
                                candidate = DefaultConfig.checkReplaceProxy(candidate);
                            }
                            HashMap<String, String> parsedHeaders = readHeaders(result);
                            if (!parsedHeaders.isEmpty()) headers.putAll(parsedHeaders);
                            if (parse == 0 && isDirectPlayable(candidate)) {
                                resolvedUrl = candidate;
                            } else {
                                error = "该线路需要网页/解析器播放，无法直接投屏";
                            }
                        } else {
                            // XML/JSON 聚合源可以直接投屏的播放地址通常是视频文件或 HLS/DASH URL。
                            // 站点解析器链接需要 App 内解析环境，不能把网页地址伪装成视频流。
                            if (isDirectPlayable(rawUrl) && TextUtils.isEmpty(bean.getPlayerUrl())) {
                                resolvedUrl = rawUrl;
                            } else {
                                error = "该线路不是可直接投屏的媒体地址";
                            }
                        }
                    }
                } catch (Throwable th) {
                    error = th.getMessage() == null ? th.getClass().getSimpleName() : th.getMessage();
                    LOG.e("cast source resolve failed " + source.getSourceName() + ": " + error);
                }
                final String resultUrl = resolvedUrl;
                final HashMap<String, String> resultHeaders = headers;
                final String resultError = error;
                MAIN.post(new Runnable() {
                    @Override public void run() { callback.onResolved(resultUrl, resultHeaders, resultError); }
                });
            }
        });
    }

    private static boolean isHttpOrDataUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String value = url.trim().toLowerCase(java.util.Locale.ROOT);
        return value.startsWith("http://") || value.startsWith("https://")
                || value.startsWith("data:application");
    }

    private static boolean isDirectPlayable(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String value = url.trim();
        if (value.startsWith("data:application")) return true;
        if (!value.startsWith("http://") && !value.startsWith("https://")) return false;
        // A number of TVBox/JX interfaces expose HLS through a gateway such as
        // /m3u8/getM3u8?name=...&url=... and do not end in .m3u8. Treat those as
        // direct media endpoints; CastMediaProxy validates the actual #EXTM3U body.
        return isHlsPlaylistUrl(value) || isDashManifestUrl(value)
                || DefaultConfig.isVideoFormat(value);
    }

    private static String stripMarkedHeaders(String url, HashMap<String, String> headers) {
        if (TextUtils.isEmpty(url)) return "";
        String marker = "@Headers=";
        int start = url.indexOf(marker);
        if (start < 0) return url;
        int valueStart = start + marker.length();
        int end = url.indexOf('@', valueStart);
        if (end < 0) return url;
        try {
            String encoded = url.substring(valueStart, end);
            String jsonText = java.net.URLDecoder.decode(encoded, "UTF-8");
            JSONObject json = new JSONObject(jsonText);
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                headers.put(key, json.optString(key, ""));
            }
            return url.substring(0, start) + url.substring(end + 1);
        } catch (Throwable ignored) {
            return url;
        }
    }

    private static HashMap<String, String> readHeaders(JSONObject result) {
        HashMap<String, String> headers = new HashMap<>();
        if (result == null) return headers;
        copyHeaderObject(headers, result.opt("header"));
        copyHeaderObject(headers, result.opt("headers"));
        String ua = result.optString("User-Agent", "");
        if (TextUtils.isEmpty(ua)) ua = result.optString("user-agent", "");
        if (TextUtils.isEmpty(ua)) ua = result.optString("UA", "");
        if (TextUtils.isEmpty(ua)) ua = result.optString("ua", "");
        String referer = result.optString("Referer", result.optString("referer", ""));
        String cookie = result.optString("Cookie", result.optString("cookie", ""));
        String origin = result.optString("Origin", result.optString("origin", ""));
        if (!TextUtils.isEmpty(ua)) headers.put("User-Agent", ua.trim());
        if (!TextUtils.isEmpty(referer)) headers.put("Referer", referer.trim());
        if (!TextUtils.isEmpty(cookie)) headers.put("Cookie", cookie.trim());
        if (!TextUtils.isEmpty(origin)) headers.put("Origin", origin.trim());
        return headers;
    }

    private static void copyHeaderObject(HashMap<String, String> out, Object raw) {
        try {
            JSONObject object = raw instanceof JSONObject ? (JSONObject) raw
                    : raw instanceof String ? new JSONObject((String) raw) : null;
            if (object == null) return;
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String normalizedKey = "ua".equalsIgnoreCase(key) ? "User-Agent" : key;
                out.put(normalizedKey, object.optString(key, ""));
            }
        } catch (Throwable ignored) { }
    }
}
