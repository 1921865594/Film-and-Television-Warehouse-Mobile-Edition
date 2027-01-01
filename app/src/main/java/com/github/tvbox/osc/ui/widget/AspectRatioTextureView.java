package com.github.tvbox.osc.ui.widget;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.TextureView;

/**
 * Compatibility shim for old layouts that may still reference AspectRatioTextureView.
 * TextureView cannot draw a background drawable and throws UnsupportedOperationException
 * when one is assigned. Ignore all background setters so a stale/alternate XML resource cannot
 * crash Activity inflation. The active scanner now uses Camera1 + AspectRatioSurfaceView.
 */
@Deprecated
public class AspectRatioTextureView extends TextureView {
    public AspectRatioTextureView(Context context) {
        super(context);
    }

    public AspectRatioTextureView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public AspectRatioTextureView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override public void setBackground(Drawable background) {
        // TextureView does not support background drawables. Deliberately ignore legacy XML attrs.
    }

    @SuppressWarnings("deprecation")
    @Override public void setBackgroundDrawable(Drawable background) {
        // Compatibility with LayoutInflater / old code paths.
    }

    @Override public void setBackgroundColor(int color) {
        // Do not convert a color into a drawable on TextureView.
    }

    @Override public void setBackgroundResource(int resid) {
        // Do not call TextureView.setBackgroundDrawable from this legacy compatibility class.
    }
}
