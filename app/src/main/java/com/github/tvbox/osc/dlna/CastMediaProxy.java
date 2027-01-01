package com.github.tvbox.osc.dlna;

import android.content.Context;
import android.text.TextUtils;
import android.util.Base64;

import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.server.RemoteServer;
import com.github.tvbox.osc.util.LOG;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.Charset;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/**
 * LAN media bridge for DLNA renderers. The phone fetches the origin using the headers used by
 * MBox's player and exposes a renderer-reachable URL. HLS child playlists, segments and key URIs
 * are rewritten through the same bridge so the renderer never needs the origin's private headers.
 */
public final class CastMediaProxy {
    private static final String PREFIX = "/cast-media/";
    private static final long TARGET_TTL_MS = TimeUnit.HOURS.toMillis(3);
    private static final int MAX_MANIFEST_BYTES = 4 * 1024 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI\\s*=\\s*([\"'])(.*?)\\1", Pattern.CASE_INSENSITIVE);
    private static final ConcurrentHashMap<String, Target> TARGETS = new ConcurrentHashMap<>();
    private static final OkHttpClient FAST_PROBE_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build();
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build();

    private CastMediaProxy() { }

    /** Returns a URL reachable from the selected renderer, or null when no LAN endpoint exists. */
    public static String registerTarget(Context context, String originUrl,
                                        Map<String, String> headers, CastDevice renderer) {
        if (context == null || TextUtils.isEmpty(originUrl)) return null;
        String origin = originUrl.trim();
        if (!origin.startsWith("http://") && !origin.startsWith("https://")) {
            LOG.i("cast-proxy reject non-http media URL scheme=" + safeScheme(origin));
            return null;
        }
        try {
            // This call starts the existing NanoHTTPD server when needed. The proxy is hosted
            // by the same LAN listener already used by TVBox and the remote-control features.
            String serverAddress = ControlManager.get().getAddress(false);
            if (TextUtils.isEmpty(serverAddress)) {
                LOG.e("cast-proxy cannot register: RemoteServer is not running");
                return null;
            }
            URI serverUri = new URI(serverAddress);
            int port = serverUri.getPort() > 0 ? serverUri.getPort() : RemoteServer.serverPort;
            String host = renderer == null ? "" : renderer.getLocalAddress();
            if (!isUsableIpv4(host)) host = serverUri.getHost();
            if (!isUsableIpv4(host)) {
                LOG.e("cast-proxy cannot register: no renderer-reachable IPv4, rendererInterface="
                        + (renderer == null ? "" : renderer.getLocalAddress()));
                return null;
            }

            pruneExpiredTargets();
            String token = UUID.randomUUID().toString().replace("-", "");
            Target target = new Target(origin, headers);
            TARGETS.put(token, target);
            String ext = streamExtension(origin);
            String rendererUrl = "http://" + host + ":" + port + PREFIX + token + "/stream." + ext;
            LOG.i("cast-proxy registered renderer=" + (renderer == null ? "unknown" : renderer.getName())
                    + " lan=" + host + ":" + port + " type=" + mimeTypeForUrl(rendererUrl)
                    + " origin=" + safeUrl(origin) + " headers=" + target.headers.keySet());
            return rendererUrl;
        } catch (Throwable error) {
            LOG.e("cast-proxy register failed: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            return null;
        }
    }

    /** Remove a temporary renderer URL after a failed/cancelled initial cast attempt. */
    public static void unregisterTarget(String rendererUrl) {
        if (TextUtils.isEmpty(rendererUrl)) return;
        try {
            URI uri = new URI(rendererUrl);
            String path = uri.getPath();
            if (TextUtils.isEmpty(path) || !path.startsWith(PREFIX)) return;
            String remainder = path.substring(PREFIX.length());
            int slash = remainder.indexOf('/');
            String token = slash >= 0 ? remainder.substring(0, slash) : remainder;
            if (!TextUtils.isEmpty(token)) {
                Target removed = TARGETS.remove(token);
                if (removed != null) LOG.i("cast-proxy target released token=" + token);
            }
        } catch (Throwable error) {
            LOG.i("cast-proxy target release failed: " + error.getClass().getSimpleName());
        }
    }

    /** Route handler called by RemoteServer for /cast-media/* GET and HEAD requests. */
    public static NanoHTTPD.Response serve(NanoHTTPD.IHTTPSession session) {
        try {
            String uri = session.getUri() == null ? "" : session.getUri();
            String[] parts = uri.split("/");
            if (parts.length < 3 || TextUtils.isEmpty(parts[2])) {
                return textResponse(NanoHTTPD.Response.Status.NOT_FOUND, "unknown media token");
            }
            String token = parts[2];
            Target target = TARGETS.get(token);
            if (target == null || System.currentTimeMillis() - target.createdAt > TARGET_TTL_MS) {
                TARGETS.remove(token);
                LOG.i("cast-proxy expired or unknown token=" + token);
                return textResponse(NanoHTTPD.Response.Status.NOT_FOUND, "media session expired");
            }
            String origin = target.originUrl;
            Map<String, String> params = session.getParms();
            boolean childRequest = params != null && !TextUtils.isEmpty(params.get("u"));
            if (childRequest) {
                String decoded = decodeUrl(params.get("u"));
                if (TextUtils.isEmpty(decoded) || !target.allowedChildUrls.contains(decoded)) {
                    LOG.i("cast-proxy rejected unregistered child resource token=" + token);
                    return textResponse(NanoHTTPD.Response.Status.FORBIDDEN, "unregistered media child URL");
                }
                origin = decoded;
            }
            if (TextUtils.isEmpty(origin) || !(origin.startsWith("http://") || origin.startsWith("https://"))) {
                return textResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "invalid media url");
            }
            boolean headOnly = session.getMethod() == NanoHTTPD.Method.HEAD;
            if (!headOnly && session.getMethod() != NanoHTTPD.Method.GET) {
                NanoHTTPD.Response response = textResponse(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "method not allowed");
                response.addHeader("Allow", "GET, HEAD");
                return response;
            }

            Request.Builder builder = new Request.Builder().url(origin)
                    .header("Accept-Encoding", "identity")
                    .header("Accept", "*/*");
            applyOriginHeaders(builder, target.headers);
            String range = findHeader(session.getHeaders(), "range");
            // Do not range-truncate an HLS manifest: TVs and our own preflight need the
            // complete playlist so every child URI can be rewritten through the proxy.
            if (!TextUtils.isEmpty(range) && !isHlsUrl(origin)) builder.header("Range", range);
            if (headOnly) builder.head(); else builder.get();

            boolean fastProbe = "1".equals(findHeader(session.getHeaders(), "x-mbox-cast-probe"));
            OkHttpClient selectedClient = fastProbe ? FAST_PROBE_CLIENT : CLIENT;
            if (fastProbe) LOG.i("cast-proxy fast preflight request token=" + token);
            okhttp3.Response upstream = selectedClient.newCall(builder.build()).execute();
            int code = upstream.code();
            String contentType = upstream.header("Content-Type", "application/octet-stream");
            LOG.i("cast-proxy request method=" + session.getMethod() + " token=" + token
                    + " status=" + code + " type=" + contentType + " range=" + range
                    + " origin=" + safeUrl(upstream.request().url().toString()));

            if (headOnly) {
                NanoHTTPD.Response response = NanoHTTPD.newFixedLengthResponse(
                        lookupStatus(code), contentType, new ByteArrayInputStream(new byte[0]), 0L);
                copyResponseHeaders(upstream, response);
                long upstreamLength = upstream.body() == null ? -1L : upstream.body().contentLength();
                if (upstreamLength >= 0L) response.addHeader("Content-Length", String.valueOf(upstreamLength));
                upstream.close();
                return response;
            }
            if (upstream.body() == null) {
                upstream.close();
                return textResponse(lookupStatus(code), "upstream returned empty body: HTTP " + code);
            }
            if (code < 200 || code >= 300) {
                byte[] errorBody = readAtMost(upstream.body().byteStream(), 8192);
                upstream.close();
                return textResponse(lookupStatus(code), "upstream HTTP " + code + ": " + new String(errorBody, UTF8));
            }

            String finalUrl = upstream.request().url().toString();
            String lowerType = contentType.toLowerCase(Locale.ROOT);
            // Only the root request inherits the parent's dynamic getM3u8 type. A child URI
            // may be a TS segment, encryption key, subtitle or poster image; never classify
            // every child as a manifest merely because its parent URL was HLS.
            boolean knownManifestChild = target.hlsManifestUrls.contains(origin)
                    || target.hlsManifestUrls.contains(finalUrl);
            boolean maybeManifest = (!childRequest && isHlsUrl(target.originUrl))
                    || knownManifestChild || isHlsUrl(origin) || isHlsUrl(finalUrl)
                    || lowerType.contains("mpegurl") || lowerType.contains("m3u8");
            LOG.i("cast-proxy classify token=" + token + " child=" + childRequest
                    + " manifest=" + maybeManifest + " contentType=" + contentType
                    + " origin=" + safeUrl(finalUrl));
            if (maybeManifest) {
                byte[] manifestBytes = readAtMost(upstream.body().byteStream(), MAX_MANIFEST_BYTES + 1);
                upstream.close();
                if (manifestBytes.length > MAX_MANIFEST_BYTES) {
                    LOG.e("cast-proxy HLS manifest too large token=" + token);
                    return textResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "HLS manifest exceeds limit");
                }
                String manifest = new String(manifestBytes, UTF8);
                if (!manifest.trim().startsWith("#EXTM3U")) {
                    LOG.e("cast-proxy expected HLS but body is not an M3U8 playlist token=" + token
                            + " bodyPrefix=" + safePrefix(manifest));
                    return textResponse(lookupStatus(415), "origin did not return an HLS manifest");
                }
                String rewritten = rewriteHlsManifest(token, target, finalUrl, manifest);
                byte[] body = rewritten.getBytes(UTF8);
                NanoHTTPD.Response response = NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "application/vnd.apple.mpegurl",
                        new ByteArrayInputStream(body), body.length);
                response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
                response.addHeader("Access-Control-Allow-Origin", "*");
                response.addHeader("Accept-Ranges", "none");
                LOG.i("cast-proxy HLS manifest rewritten token=" + token + " bytes=" + body.length
                        + " origin=" + safeUrl(finalUrl));
                return response;
            }

            String mime = normalizeMime(contentType, origin);
            long length = upstream.body().contentLength();
            InputStream stream = new ClosingInputStream(upstream.body().byteStream(), upstream);
            NanoHTTPD.Response response;
            if (length >= 0L) {
                response = NanoHTTPD.newFixedLengthResponse(lookupStatus(code), mime, stream, length);
            } else {
                response = NanoHTTPD.newChunkedResponse(lookupStatus(code), mime, stream);
            }
            copyResponseHeaders(upstream, response);
            response.addHeader("Access-Control-Allow-Origin", "*");
            response.addHeader("Cache-Control", "no-store");
            LOG.i("cast-proxy stream opened token=" + token + " status=" + code + " mime=" + mime
                    + " length=" + length + " range=" + upstream.header("Content-Range", ""));
            return response;
        } catch (Throwable error) {
            LOG.e("cast-proxy request failed: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            return textResponse(lookupStatus(502),
                    "MBox media proxy failed: " + error.getClass().getSimpleName());
        }
    }

    private static String rewriteHlsManifest(String token, Target target, String baseUrl, String manifest) {
        StringBuilder output = new StringBuilder(manifest.length() + 512);
        String[] lines = manifest.split("\\r?\\n", -1);
        boolean expectVariantPlaylist = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                output.append(line);
            } else if (trimmed.startsWith("#")) {
                if (trimmed.regionMatches(true, 0, "#EXT-X-STREAM-INF", 0, 17)) {
                    expectVariantPlaylist = true;
                }
                output.append(rewriteUriAttributes(token, target, baseUrl, line));
            } else {
                output.append(proxyResourceUrl(token, target, baseUrl, trimmed, expectVariantPlaylist));
                expectVariantPlaylist = false;
            }
            if (i < lines.length - 1) output.append('\n');
        }
        return output.toString();
    }

    private static String rewriteUriAttributes(String token, Target target, String baseUrl, String line) {
        Matcher matcher = URI_ATTRIBUTE.matcher(line);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String raw = matcher.group(2);
            String replacement = proxyResourceUrl(token, target, baseUrl, raw);
            matcher.appendReplacement(buffer, Matcher.quoteReplacement("URI=" + matcher.group(1)
                    + replacement + matcher.group(1)));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private static String proxyResourceUrl(String token, Target target, String baseUrl, String relativeOrAbsolute) {
        return proxyResourceUrl(token, target, baseUrl, relativeOrAbsolute, false);
    }

    private static String proxyResourceUrl(String token, Target target, String baseUrl,
                                           String relativeOrAbsolute, boolean manifestChild) {
        String raw = relativeOrAbsolute == null ? "" : relativeOrAbsolute.trim();
        if (raw.isEmpty() || raw.startsWith("data:") || raw.startsWith("skd:")) return raw;
        try {
            HttpUrl base = HttpUrl.parse(baseUrl);
            if (base == null) return raw;
            HttpUrl resolved = base.resolve(raw);
            if (resolved == null) return raw;
            String absolute = resolved.toString();
            target.allowedChildUrls.add(absolute);
            // Some malformed/master playlists place poster artwork near variant entries.
            // An explicit image/segment/key suffix always wins over the parent's variant hint.
            boolean childIsManifest = !isExplicitMediaResource(absolute)
                    && (manifestChild || isHlsUrl(absolute));
            if (childIsManifest) target.hlsManifestUrls.add(absolute);
            String encoded = Base64.encodeToString(absolute.getBytes(UTF8),
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            // Preserve a harmless suffix on the LAN URL. The probe and some TV renderers
            // inspect the path extension, while the upstream URL remains protected in `u`.
            String suffix = childIsManifest ? ".m3u8" : resourceSuffix(absolute);
            return PREFIX + token + "/resource" + suffix + "?u=" + encoded;
        } catch (Throwable error) {
            LOG.i("cast-proxy cannot rewrite HLS child URI: " + error.getClass().getSimpleName());
            return raw;
        }
    }

    private static boolean isExplicitMediaResource(String value) {
        try {
            String path = new URI(value).getPath();
            if (TextUtils.isEmpty(path)) return false;
            return path.toLowerCase(Locale.ROOT).matches(".*\\.(ts|m4s|mp4|m4v|aac|mp3|key|jpg|jpeg|png|webp|gif|vtt|webvtt|mkv|webm)$");
        } catch (Throwable ignored) { return false; }
    }

    private static String resourceSuffix(String value) {
        try {
            String path = new URI(value).getPath();
            if (TextUtils.isEmpty(path)) return "";
            int dot = path.lastIndexOf('.');
            if (dot < 0 || dot < path.lastIndexOf('/')) return "";
            String ext = path.substring(dot).toLowerCase(Locale.ROOT);
            if (ext.matches("\\.(ts|m4s|mp4|m4v|aac|mp3|key|jpg|jpeg|png|webp|gif|vtt|webvtt|mpd|mkv|webm)")) {
                return ext;
            }
        } catch (Throwable ignored) { }
        return "";
    }

    private static void applyOriginHeaders(Request.Builder builder, Map<String, String> headers) {
        boolean hasUserAgent = false;
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String name = entry.getKey();
                String value = entry.getValue();
                if (TextUtils.isEmpty(name) || value == null) continue;
                String lower = name.trim().toLowerCase(Locale.ROOT);
                if ("ua".equals(lower)) name = "User-Agent";
                if ("user-agent".equalsIgnoreCase(name)) hasUserAgent = true;
                if ("host".equals(lower) || "connection".equals(lower) || "content-length".equals(lower)
                        || "transfer-encoding".equals(lower) || "accept-encoding".equals(lower)
                        || "range".equals(lower) || "proxy-connection".equals(lower)) continue;
                try { builder.header(name, value); } catch (Throwable error) {
                    LOG.i("cast-proxy skip invalid origin header name=" + name);
                }
            }
        }
        if (!hasUserAgent) builder.header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36");
    }

    private static void copyResponseHeaders(okhttp3.Response upstream, NanoHTTPD.Response response) {
        String[] names = {"Content-Range", "Accept-Ranges", "Last-Modified", "ETag", "Expires"};
        for (String name : names) {
            String value = upstream.header(name);
            if (!TextUtils.isEmpty(value)) response.addHeader(name, value);
        }
    }

    private static String decodeUrl(String encoded) {
        try {
            byte[] decoded = Base64.decode(encoded, Base64.URL_SAFE | Base64.NO_WRAP);
            String url = new String(decoded, UTF8);
            return url.startsWith("http://") || url.startsWith("https://") ? url : null;
        } catch (Throwable ignored) { return null; }
    }

    private static String streamExtension(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (isHlsUrl(lower)) return "m3u8";
        if (lower.contains(".mpd") || lower.contains("do=mpd")) return "mpd";
        if (lower.matches(".*\\.(mp4|m4v)([?#].*)?$")) return "mp4";
        if (lower.contains(".ts") || lower.contains("type=ts")) return "ts";
        if (lower.contains(".webm")) return "webm";
        if (lower.contains(".mp3")) return "mp3";
        return "media";
    }

    public static String mimeTypeForUrl(String url) {
        String lower = url == null ? "" : url.toLowerCase(Locale.ROOT);
        if (isHlsUrl(lower)) return "application/vnd.apple.mpegurl";
        if (lower.contains(".mpd") || lower.contains("do=mpd")) return "application/dash+xml";
        if (lower.contains(".ts") || lower.contains("type=ts")) return "video/mp2t";
        if (lower.matches(".*\\.(mp4|m4v)([?#].*)?$")) return "video/mp4";
        if (lower.contains(".webm")) return "video/webm";
        if (lower.contains(".mp3")) return "audio/mpeg";
        if (lower.contains(".mkv")) return "video/x-matroska";
        return "video/*";
    }

    private static String normalizeMime(String upstreamMime, String url) {
        if (!TextUtils.isEmpty(upstreamMime)) {
            String mime = upstreamMime.split(";", 2)[0].trim();
            if (!"application/octet-stream".equalsIgnoreCase(mime)) return mime;
        }
        return mimeTypeForUrl(url);
    }

    private static boolean isHlsUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        try {
            URI parsed = new URI(url);
            String path = parsed.getPath() == null ? "" : parsed.getPath().toLowerCase(Locale.ROOT);
            // A child segment/key may inherit an m3u8 token in its query or parent path.
            // Never mistake known media payloads for a playlist, otherwise the proxy would
            // parse TS/MP4 bytes as UTF-8 and return HTTP 415 to the renderer.
            if (path.matches(".*\\.(ts|m4s|mp4|m4v|aac|mp3|key|jpg|jpeg|png|vtt|webvtt)$")) {
                return false;
            }
            if (path.endsWith(".m3u8") || path.contains("getm3u8") || path.contains("/m3u8/")) {
                return true;
            }
            String query = parsed.getRawQuery();
            if (query != null) {
                String queryLower = query.toLowerCase(Locale.ROOT);
                if (queryLower.contains("do=m3u8") || queryLower.matches(".*(?:^|&)type=m3u8(?:&|$).*")
                        || queryLower.matches(".*(?:^|&)(?:url|file|path)=[^&]*\\.m3u8(?:&|$).*")) {
                    return true;
                }
            }
        } catch (Throwable ignored) { }
        return lower.endsWith(".m3u8") || lower.contains("getm3u8") || lower.contains("do=m3u8");
    }

    private static NanoHTTPD.Response.Status lookupStatus(int code) {
        NanoHTTPD.Response.Status status = NanoHTTPD.Response.Status.lookup(code);
        return status == null ? NanoHTTPD.Response.Status.INTERNAL_ERROR : status;
    }

    private static NanoHTTPD.Response textResponse(NanoHTTPD.Response.Status status, String text) {
        byte[] bytes = (text == null ? "" : text).getBytes(UTF8);
        return NanoHTTPD.newFixedLengthResponse(status, "text/plain; charset=utf-8",
                new ByteArrayInputStream(bytes), bytes.length);
    }

    private static byte[] readAtMost(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 16384));
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while (total < maxBytes && (count = input.read(buffer, 0, Math.min(buffer.length, maxBytes - total))) >= 0) {
            if (count == 0) continue;
            output.write(buffer, 0, count);
            total += count;
        }
        return output.toByteArray();
    }

    private static String findHeader(Map<String, String> headers, String key) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && key.equalsIgnoreCase(entry.getKey())) return entry.getValue();
        }
        return null;
    }

    private static boolean isUsableIpv4(String host) {
        if (TextUtils.isEmpty(host) || host.startsWith("127.") || "0.0.0.0".equals(host)) return false;
        try {
            InetAddress address = InetAddress.getByName(host);
            return address.getAddress().length == 4 && !address.isLoopbackAddress() && !address.isAnyLocalAddress();
        } catch (Throwable ignored) { return false; }
    }

    private static String safeScheme(String url) {
        int colon = url == null ? -1 : url.indexOf(':');
        return colon > 0 ? url.substring(0, colon) : "unknown";
    }

    private static String safeUrl(String url) {
        try {
            URI uri = new URI(url);
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "")
                    + (uri.getPath() == null ? "" : uri.getPath());
        } catch (Throwable ignored) { return "<invalid-url>"; }
    }

    private static String safePrefix(String value) {
        if (value == null) return "";
        String clean = value.replace('\n', ' ').replace('\r', ' ');
        return clean.length() > 100 ? clean.substring(0, 100) : clean;
    }

    private static void pruneExpiredTargets() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Target>> iterator = TARGETS.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Target> entry = iterator.next();
            if (now - entry.getValue().createdAt > TARGET_TTL_MS) TARGETS.remove(entry.getKey(), entry.getValue());
        }
        if (TARGETS.size() > 256) {
            iterator = TARGETS.entrySet().iterator();
            int removeCount = TARGETS.size() - 192;
            while (iterator.hasNext() && removeCount-- > 0) TARGETS.remove(iterator.next().getKey());
        }
    }

    private static final class Target {
        final String originUrl;
        final java.util.HashMap<String, String> headers = new java.util.HashMap<>();
        final Set<String> allowedChildUrls = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
        final Set<String> hlsManifestUrls = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
        final long createdAt = System.currentTimeMillis();
        Target(String originUrl, Map<String, String> sourceHeaders) {
            this.originUrl = originUrl;
            if (sourceHeaders != null) headers.putAll(sourceHeaders);
        }
    }

    private static final class ClosingInputStream extends FilterInputStream {
        private final okhttp3.Response response;
        ClosingInputStream(InputStream input, okhttp3.Response response) {
            super(input);
            this.response = response;
        }
        @Override public void close() throws IOException {
            try { super.close(); } finally { response.close(); }
        }
    }
}
