/*
 * Copyright (C) 2025 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.samsung.biometrics;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

public final class MaskView implements DisplayBrightnessMonitor.OnBrightnessListener {
    private static final String TAG = "SB_MaskView";
    private static final int DEFAULT_BRIGHTNESS = 127;
    private static final float BRIGHTNESS_CONTROL_FACTOR = 1.0f;

    private final Context mContext;
    private final WindowManager mWm;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final DisplayManager mDisplayManager;
    private final DisplayBrightnessMonitor mDisplayBrightnessMonitor;
    private final DisplaySolution mDisplaySolution;

    private View mRoot;
    private HoleMaskView mMaskContentView;
    private boolean mAdded;
    private float mUdfpsBrightness;
    private float mUdfpsNits;
    private int mCompensatedBaseBrightness = -1;
    private int mLastRotation = Surface.ROTATION_0;
    private Runnable mPendingFirstFrameDrawCallback;
    private boolean mFirstFrameDrawCallbackFired;
    private final DisplayManager.DisplayListener mDisplayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {}

                @Override
                public void onDisplayRemoved(int displayId) {}

                @Override
                public void onDisplayChanged(int displayId) {
                    if (!mAdded) return;
                    final Display d = mContext.getDisplay();
                    if (d == null || d.getDisplayId() != displayId) return;
                    final int rotation = d.getRotation();
                    if (rotation == mLastRotation) return;
                    mLastRotation = rotation;
                    refreshLayout();
                }
            };

    public MaskView(Context context) {
        mContext = context;
        mWm = context.getSystemService(WindowManager.class);
        mDisplayManager = context.getSystemService(DisplayManager.class);
        mDisplayBrightnessMonitor = DisplayBrightnessMonitor.getInstance();
        mDisplaySolution = new DisplaySolution(context);
    }

    public void setUdfpsParams(float brightness, float nits) {
        mUdfpsBrightness = brightness;
        mUdfpsNits = nits;
    }

    public void start() {
        mDisplayBrightnessMonitor.registerListener(this);
    }

    public void stop() {
        mDisplayBrightnessMonitor.unregisterListener(this);
    }

    public void setBrightnessCompensationSource(int displayBrightness) {
        mCompensatedBaseBrightness = displayBrightness;
        if (mAdded) updateBackgroundColor(displayBrightness);
    }

    public void clearBrightnessCompensationSource() {
        mCompensatedBaseBrightness = -1;
        if (mAdded) updateBackgroundColor(-1);
    }

    @Override
    public void onBrightnessChanged(int brightness) {
        updateBackgroundColor(brightness);
    }

    public void show() {
        show(null);
    }

    public void show(Runnable onFirstFrameDrawn) {
        mMain.post(() -> {
            if (mAdded) {
                if (onFirstFrameDrawn != null && mMaskContentView != null) {
                    mMaskContentView.postOnAnimation(onFirstFrameDrawn);
                }
                return;
            }
            ensureView();
            mPendingFirstFrameDrawCallback = onFirstFrameDrawn;
            mFirstFrameDrawCallbackFired = false;
            Display d = mContext.getDisplay();
            if (d != null) mLastRotation = d.getRotation();
            updateBackgroundColor(-1);
            mWm.addView(mRoot, buildLayoutParams());
            if (mDisplayManager != null) {
                mDisplayManager.registerDisplayListener(mDisplayListener, mMain);
            }
            mAdded = true;
        });
    }

    public void hide() {
        mMain.post(() -> {
            if (!mAdded) return;
            try {
                mPendingFirstFrameDrawCallback = null;
                mFirstFrameDrawCallbackFired = false;
                if (mDisplayManager != null) {
                    mDisplayManager.unregisterDisplayListener(mDisplayListener);
                }
                mWm.removeViewImmediate(mRoot);
            } finally {
                mAdded = false;
            }
        });
    }

    public boolean isShowing() {
        return mAdded;
    }

    public void refreshLayout() {
        mMain.post(() -> {
            if (!mAdded || mRoot == null) return;
            try {
                mWm.updateViewLayout(mRoot, buildLayoutParams());
                if (mMaskContentView != null) mMaskContentView.invalidate();
            } catch (Throwable t) {
                Log.w(TAG, "refreshLayout failed", t);
            }
        });
    }

    private void dispatchFirstFrameDrawnIfNeeded() {
        if (mFirstFrameDrawCallbackFired) return;
        final Runnable cb = mPendingFirstFrameDrawCallback;
        if (cb == null) return;
        mFirstFrameDrawCallbackFired = true;
        mPendingFirstFrameDrawCallback = null;
        mMain.post(cb);
    }

    private void ensureView() {
        if (mRoot != null) return;

        FrameLayout root = new FrameLayout(mContext);
        mMaskContentView = new HoleMaskView(mContext);
        root.addView(mMaskContentView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mRoot = root;
        mRoot.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
    }

    private WindowManager.LayoutParams buildLayoutParams() {
        Point size = new Point();
        Display d = mContext.getDisplay();
        if (d != null) {
            d.getRealSize(size);
        } else {
            size.x = WindowManager.LayoutParams.MATCH_PARENT;
            size.y = WindowManager.LayoutParams.MATCH_PARENT;
        }

        final int flags =
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;

        int type = WindowManager.LayoutParams.TYPE_DISPLAY_OVERLAY;

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                size.x,
                size.y,
                type,
                flags,
                PixelFormat.TRANSLUCENT
        );

        lp.flags &= ~WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR;
        lp.privateFlags =
                WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY
                        | WindowManager.LayoutParams.PRIVATE_FLAG_IS_ROUNDED_CORNERS_OVERLAY;
//      lp.gravity = Gravity.T    OP | Gravity.START;
        lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.setTitle("Dim Layer for UDFPS");

        return lp;
    }

    public void updateBackgroundColor(int displayBrightness) {
        if (mRoot == null) return;

        // While brightness boost is active, always compute mask alpha from the pre-press
        // brightness. Otherwise brightness monitor callbacks (now reporting max brightness)
        // will collapse the mask alpha to ~0 and the dim layer appears to disappear.
        if (mCompensatedBaseBrightness >= 0) {
            displayBrightness = mCompensatedBaseBrightness;
        } else if (displayBrightness < 0) {
            displayBrightness = mDisplayBrightnessMonitor.getCurrentBrightness();
        }
        if (displayBrightness < 0) {
            displayBrightness = DEFAULT_BRIGHTNESS;
        }

        float alpha = mDisplaySolution.getAlphaMaskLevel(displayBrightness, mUdfpsBrightness,
                BRIGHTNESS_CONTROL_FACTOR);
        alpha = Math.max(0.0f, Math.min(1.0f, alpha));
        int maskAlpha = Math.round(255f * alpha);
        int argb = (maskAlpha << 24);

        Log.i(TAG, "updateBackgroundColor: " + Integer.toHexString(argb) + ", " + mUdfpsBrightness + ", " + maskAlpha);
        if (mMaskContentView != null) {
            mMaskContentView.setMaskAlpha(maskAlpha);
        } else {
            mRoot.setBackgroundColor(argb);
        }
    }

    private final class HoleMaskView extends View {
        private static final String TAG = "SB_HoleMaskView";

        private final Paint mDimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final int[] mUdfpsProps;

        private int mMaskAlpha;

        HoleMaskView(Context context) {
            super(context);
            mDimPaint.setStyle(Paint.Style.FILL);
            mUdfpsProps = loadUdfpsProps(context);
        }

        void setMaskAlpha(int alpha) {
            mMaskAlpha = Math.max(0, Math.min(255, alpha));
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            if (mMaskAlpha <= 0) return;

            final int w = getWidth();
            final int h = getHeight();
            if (w <= 0 || h <= 0) return;

            mDimPaint.setColor((mMaskAlpha << 24));

            mPath.reset();
            mPath.setFillType(Path.FillType.EVEN_ODD);
            mPath.addRect(0, 0, w, h, Path.Direction.CW);

            if (mUdfpsProps != null && mUdfpsProps.length >= 3) {
                final int naturalWidth = Math.min(w, h);
                final int naturalHeight = Math.max(w, h);
                final Point rotated = rotatePointFromNatural(
                        mUdfpsProps[0], mUdfpsProps[1], getDisplayRotation(),
                        naturalWidth, naturalHeight);
                final float radius = (float) mUdfpsProps[2];
                mPath.addCircle(rotated.x, rotated.y, radius, Path.Direction.CCW);
            } else {
                Log.w(TAG, "Missing UDFPS sensor props, drawing full dim layer");
            }

            canvas.drawPath(mPath, mDimPaint);
            dispatchFirstFrameDrawnIfNeeded();
        }

        private int getDisplayRotation() {
            Display d = getDisplay();
            return d != null ? d.getRotation() : Surface.ROTATION_0;
        }

        private int[] loadUdfpsProps(Context context) {
            try {
                Resources r = context.getResources();
                return r.getIntArray(com.android.internal.R.array.config_udfps_sensor_props);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to load config_udfps_sensor_props", t);
                return null;
            }
        }

        private Point rotatePointFromNatural(int x, int y, int rotation,
                int naturalWidth, int naturalHeight) {
            switch (rotation) {
                case Surface.ROTATION_90:
                    return new Point(y, naturalWidth - x);
                case Surface.ROTATION_180:
                    return new Point(naturalWidth - x, naturalHeight - y);
                case Surface.ROTATION_270:
                    return new Point(naturalHeight - y, x);
                case Surface.ROTATION_0:
                default:
                    return new Point(x, y);
            }
        }
    }
}
