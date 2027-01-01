package com.github.tvbox.osc.ui.widget;

import android.content.Context;
import android.util.AttributeSet;
import android.view.SurfaceView;
import android.view.View;

/**
 * SurfaceView 按相机预览流宽高比测量；默认 center-crop 填满扫码卡片，保持比例不变形。
 */
public class AspectRatioSurfaceView extends SurfaceView {
    private float aspectRatio = 4f / 3f;
    private boolean cropToFill = false;

    public AspectRatioSurfaceView(Context context) {
        super(context);
        configureSurfaceLayer();
    }

    public AspectRatioSurfaceView(Context context, AttributeSet attrs) {
        super(context, attrs);
        configureSurfaceLayer();
    }

    public AspectRatioSurfaceView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        configureSurfaceLayer();
    }

    private void configureSurfaceLayer() {
        // Use the default SurfaceView layer. Putting this surface above the whole Activity
        // causes vendor compositors to cover sibling views and may show an empty/black surface.
        setZOrderOnTop(false);
        setZOrderMediaOverlay(false);
    }

    /** true: center-crop the source to fill the viewport without stretching; false: fit-center. */
    public void setCropToFill(boolean crop) {
        if (cropToFill != crop) {
            cropToFill = crop;
            requestLayout();
        }
    }

    public void setAspectRatio(float ratio) {
        if (ratio > 0f && !Float.isNaN(ratio) && !Float.isInfinite(ratio)
                && Math.abs(aspectRatio - ratio) > 0.001f) {
            aspectRatio = ratio;
            requestLayout();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int maxWidth = MeasureSpec.getSize(widthMeasureSpec);
        int maxHeight = MeasureSpec.getSize(heightMeasureSpec);
        if (maxWidth <= 0 || maxHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        float availableRatio = maxWidth / (float) maxHeight;
        int measuredWidth;
        int measuredHeight;
        if (cropToFill) {
            // Center-crop: choose the dimension that covers the complete viewport. The parent
            // clips the overflow, keeping the preview large while preserving the camera ratio.
            if (availableRatio > aspectRatio) {
                measuredWidth = maxWidth;
                measuredHeight = Math.round(measuredWidth / aspectRatio);
            } else {
                measuredHeight = maxHeight;
                measuredWidth = Math.round(measuredHeight * aspectRatio);
            }
        } else if (availableRatio > aspectRatio) {
            measuredHeight = maxHeight;
            measuredWidth = Math.round(measuredHeight * aspectRatio);
        } else {
            measuredWidth = maxWidth;
            measuredHeight = Math.round(measuredWidth / aspectRatio);
        }
        measuredWidth = Math.max(1, measuredWidth);
        measuredHeight = Math.max(1, measuredHeight);
        setMeasuredDimension(measuredWidth, measuredHeight);
    }
}
