/*
 * Copyright (C) 2025 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.samsung.biometrics;

import android.content.Context;
import android.hardware.biometrics.BiometricStateListener;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Slog;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class SamsungOpticalUdfpsService implements DisplayStateListener.OnDisplayStateChangedListener,
BioStateListener.OnBiometricStateChangedListener {
    private static final String TAG = "SB_OpticalUdfpsService";
    private static final String MASK_BRIGHTNESS_PATH = "/sys/class/lcd/panel/mask_brightness";
    private static final String HAL_FP_PRESS_STATE_PATH = "/data/vendor/biometrics/fp_press_state";
    private static final String HAL_FP_PRESS_STATE_DIR = "/data/vendor/biometrics";
    private static final String HAL_FP_PRESS_STATE_FILE = "fp_press_state";
    private static final String PANEL_BRIGHTNESS_PATH = "/sys/class/backlight/panel0-backlight/brightness";
    private static final String PANEL_MAX_BRIGHTNESS_PATH = "/sys/class/backlight/panel0-backlight/max_brightness";
    private static final String SETTINGS_KEY_UDFPS_DISABLE_BRIGHTNESS_ADJUSTMENT =
            "udfps_disable_brightness_adjustment";
    private static final long MASK_FIRST_FRAME_FALLBACK_EXTRA_MS = 250;

    private final DisplayStateListener mDisplayStateListener;
    private final BioStateListener mBioStateListener;
    private final MaskView mMaskView;
    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private float mUdfpsBrightness;
    private float mUdfpsNits;
    private long mMaskEnterTransitionDelayMs;
    private long mMaskExitTransitionDelayMs;

    private int mDisplayState;
    private int mBiometricState;
    private boolean mSensorPressed;
    private boolean mBrightnessBoostActive;
    private int mSavedBrightness = -1;
    private boolean mPressObserverRunning;
    private boolean mPressStateArmed;
    private final Runnable mDeferredPressStateRefresh = this::refreshPressStateFromSysfs;
    private final Runnable mDeferredEnableBrightnessBoost = this::runDeferredEnableBrightnessBoost;
    private final Runnable mDeferredHideMaskAfterExit = this::runDeferredHideMaskAfterExit;

    private final FileObserver mHalFpPressStateObserver =
            new FileObserver(new File(HAL_FP_PRESS_STATE_DIR),
                    FileObserver.CLOSE_WRITE | FileObserver.MODIFY
                            | FileObserver.MOVED_TO | FileObserver.CREATE) {
                @Override
                public void onEvent(int event, String path) {
                    if (path != null && !HAL_FP_PRESS_STATE_FILE.equals(path)) {
                        return;
                    }
                    // A real write event on the HAL press-state file is authoritative.
                    // Arm reads here so we don't depend on ACTION_SENSOR_TOUCH timing.
                    mPressStateArmed = true;
                    refreshPressStateFromSysfs();
                }
            };

    public SamsungOpticalUdfpsService(Context context) {
        Slog.i(TAG, "SamsungOpticalUdfpsService is starting");
        mContext = context;

        mDisplayStateListener = new DisplayStateListener(context, this);
        mBioStateListener = new BioStateListener(context, this);

        mMaskView = new MaskView(context);

        mDisplayStateListener.register();
        mBioStateListener.register();

        // Initialize HBM Brightness
        mUdfpsBrightness = Float.parseFloat(context.getResources().getString(org.lineageos.samsung.biometrics.R.string.config_Display_Solution_Udfps_Brightness));
        mUdfpsNits = Float.parseFloat(context.getResources().getString(org.lineageos.samsung.biometrics.R.string.config_Display_Solution_Udfps_Nits));

        if (mUdfpsBrightness <= 0.0f) {
            mUdfpsBrightness = 319.0f;
            Slog.w(TAG, "Use default value for UDFPS brightness: " + mUdfpsBrightness);
        }

        if (mUdfpsNits <= 0.0f) {
            mUdfpsNits = 525.0f;
            Slog.w(TAG, "Set default value for UDFPS nits: " + mUdfpsNits);
        }

        mMaskEnterTransitionDelayMs = context.getResources().getInteger(
                org.lineageos.samsung.biometrics.R.integer.config_Udfps_Mask_Enter_Transition_Delay_Ms);
        mMaskExitTransitionDelayMs = context.getResources().getInteger(
                org.lineageos.samsung.biometrics.R.integer.config_Udfps_Mask_Exit_Transition_Delay_Ms);

        mMaskView.setUdfpsParams(mUdfpsBrightness, mUdfpsNits);

        byte[] bytes = Integer.toString((int) Math.round(mUdfpsBrightness)).getBytes(StandardCharsets.UTF_8);
        Utils.writeFile(new File(MASK_BRIGHTNESS_PATH), bytes);
    }

    public void destroy() {
        Slog.i(TAG, "Destroying SamsungOpticalUdfpsService");
        mHandler.removeCallbacks(mDeferredPressStateRefresh);
        mHandler.removeCallbacks(mDeferredEnableBrightnessBoost);
        mHandler.removeCallbacks(mDeferredHideMaskAfterExit);
        mDisplayStateListener.unregister();
        mBioStateListener.unregister();
        stopPressObserver();
        setBrightnessBoost(false);
        mMaskView.hide();
        mMaskView.stop();
    }

    @Override
    public void onDisplayStateChanged(int displayState) {
        Slog.d(TAG, "onDisplayStateChanged new=" + displayState + " prev=" + mDisplayState
                + " bio=" + mBiometricState + " pressed=" + mSensorPressed
                + " armed=" + mPressStateArmed + " observer=" + mPressObserverRunning);
        mDisplayState = displayState;
        if (displayState == 2 || displayState == 1) { // OFF or Lockscreen
            mSensorPressed = false;
            mPressStateArmed = false;
        }
        updateMaskView();
    }

    @Override
    public void onHardwareIgnoreTouchesChanged(boolean shouldIgnore) {
        Slog.d(TAG, "onHardwareIgnoreTouchesChanged ignore=" + shouldIgnore
                + " display=" + mDisplayState + " bio=" + mBiometricState
                + " pressed=" + mSensorPressed + " armed=" + mPressStateArmed
                + " observer=" + mPressObserverRunning);
        if (shouldIgnore) {
            // Treat "ignore touches" as a touch pipeline transition, not a press signal.
            // If we still think the sensor is pressed, clear the stale state to avoid
            // lockscreen mask/boost getting stuck from a missed pointer-up.
            if (mSensorPressed) {
                mSensorPressed = false;
            }
        } else if (mSensorPressed) {
            mSensorPressed = false;
        }
        updateMaskView();
    }

    @Override
    public void onBiometricStateChanged(int newState) {
        Slog.d(TAG, "onBiometricStateChanged new=" + newState + " prev=" + mBiometricState
                + " display=" + mDisplayState + " pressed=" + mSensorPressed
                + " armed=" + mPressStateArmed + " observer=" + mPressObserverRunning);
        mBiometricState = newState;
        updateMaskView();
    }

    @Override
    public void onBiometricAction(int action) {
        Slog.d(TAG, "onBiometricAction action=" + action + " display=" + mDisplayState
                + " bio=" + mBiometricState + " pressed=" + mSensorPressed
                + " armed=" + mPressStateArmed + " observer=" + mPressObserverRunning);
        if (action == BiometricStateListener.ACTION_SENSOR_TOUCH) {
            mPressStateArmed = true;
            refreshPressStateFromSysfs();
            // FileObserver delivery can lag behind the touch callback; re-read shortly after.
            mHandler.removeCallbacks(mDeferredPressStateRefresh);
            mHandler.postDelayed(mDeferredPressStateRefresh, 20);
        }
    }

    private void updateMaskView() {
        final boolean disableBrightnessAdjustment = isBrightnessAdjustmentDisabled();
        boolean authSessionActive = false;

        switch (mBiometricState) {
            case 0: // IDLE
                authSessionActive = false;
                break;
            case 1: // ENROLLING
                authSessionActive = true;
                break;
            case 2: // KEYGUARD_AUTH
                authSessionActive = true;
                break;
            case 3: // BIOMETRIC_PROMPT_AUTH
                authSessionActive = true;
                break;
            default:
                break;
        }

        // Never keep the mask/boost path active while the display is turning off/off.
        // This avoids a stale press-state causing a brief max-brightness flash on power-off.
        if (mDisplayState == 2) { // OFF
            authSessionActive = false;
        }

        if (disableBrightnessAdjustment) {
            authSessionActive = false;
        }

        updatePressObserver(authSessionActive);
        final boolean shouldShow = authSessionActive && mSensorPressed;
        Slog.d(TAG, "updateMaskView display=" + mDisplayState + " bio=" + mBiometricState
                + " disableToggle=" + disableBrightnessAdjustment
                + " authActive=" + authSessionActive
                + " pressed=" + mSensorPressed
                + " armed=" + mPressStateArmed
                + " observer=" + mPressObserverRunning
                + " shouldShow=" + shouldShow
                + " boostActive=" + mBrightnessBoostActive);

        if (shouldShow) {
            mHandler.removeCallbacks(mDeferredHideMaskAfterExit);
            final long enterDelay = mMaskEnterTransitionDelayMs;
            mMaskView.show(() -> onMaskFirstFrameShown(enterDelay));
            mMaskView.start();
            mHandler.removeCallbacks(mDeferredEnableBrightnessBoost);
            // Safety fallback in case the first-frame callback is missed.
            mHandler.postDelayed(mDeferredEnableBrightnessBoost,
                    enterDelay + MASK_FIRST_FRAME_FALLBACK_EXTRA_MS);
        } else {
            mHandler.removeCallbacks(mDeferredEnableBrightnessBoost);
            // Exit path: restore brightness first so the full screen doesn't stay bright
            // after auth timeout/success while the mask has already been hidden.
            setBrightnessBoost(false);
            mHandler.removeCallbacks(mDeferredHideMaskAfterExit);
            final long exitDelay = mMaskExitTransitionDelayMs;
            if (exitDelay <= 0) {
                runDeferredHideMaskAfterExit();
            } else {
                mHandler.postDelayed(mDeferredHideMaskAfterExit, exitDelay);
            }
        }
    }

    private void refreshPressStateFromSysfs() {
        if (!mPressObserverRunning || !mPressStateArmed) {
            Slog.d(TAG, "refreshPressStateFromSysfs skipped observer=" + mPressObserverRunning
                    + " armed=" + mPressStateArmed);
            return;
        }
        final boolean oldPressed = mSensorPressed;

        final Integer halPress = readIntSysfsStrict(HAL_FP_PRESS_STATE_PATH);
        if (halPress != null) {
            Slog.d(TAG, "refreshPressStateFromSysfs halPress=" + halPress
                    + " oldPressed=" + oldPressed);
            mSensorPressed = halPress != 0;
        } else {
            Slog.w(TAG, "refreshPressStateFromSysfs failed to read " + HAL_FP_PRESS_STATE_PATH);
            return;
        }

        if (oldPressed != mSensorPressed) {
            Slog.i(TAG, "Sensor pressed state changed: " + mSensorPressed);
            updateMaskView();
        }
    }

    private void setBrightnessBoost(boolean enable) {
        if (enable == mBrightnessBoostActive) return;
        Slog.d(TAG, "setBrightnessBoost enable=" + enable + " active=" + mBrightnessBoostActive
                + " saved=" + mSavedBrightness);

        if (enable) {
            final int currentBrightness = readIntSysfs(PANEL_BRIGHTNESS_PATH, -1);
            final int maxBrightness = readIntSysfs(PANEL_MAX_BRIGHTNESS_PATH, -1);
            Slog.d(TAG, "setBrightnessBoost brightness current=" + currentBrightness
                    + " max=" + maxBrightness);
            if (currentBrightness > 0) {
                mSavedBrightness = currentBrightness;
                mMaskView.setBrightnessCompensationSource(currentBrightness);
            }
            if (maxBrightness > 0) {
                writeIntSysfs(PANEL_BRIGHTNESS_PATH, maxBrightness);
                Slog.i(TAG, "Enabled FOD brightness boost: " + maxBrightness
                        + " (saved=" + mSavedBrightness + ")");
            }
            mBrightnessBoostActive = true;
            return;
        }

        if (mSavedBrightness > 0) {
            writeIntSysfs(PANEL_BRIGHTNESS_PATH, mSavedBrightness);
            Slog.i(TAG, "Restored brightness after FOD press: " + mSavedBrightness);
        }
        mSavedBrightness = -1;
        mBrightnessBoostActive = false;
    }

    private void runDeferredEnableBrightnessBoost() {
        // Re-check state at execution time to avoid late boost after release/stale transitions.
        final boolean disableBrightnessAdjustment = isBrightnessAdjustmentDisabled();
        final boolean maskShowing = mMaskView != null && mMaskView.isShowing();
        final boolean shouldEnable = !disableBrightnessAdjustment
                && mPressObserverRunning
                && mPressStateArmed
                && mSensorPressed
                && maskShowing;
        Slog.d(TAG, "deferredEnableBrightnessBoost shouldEnable=" + shouldEnable
                + " pressed=" + mSensorPressed + " armed=" + mPressStateArmed
                + " observer=" + mPressObserverRunning + " maskShowing=" + maskShowing);
        if (shouldEnable) {
            setBrightnessBoost(true);
        }
    }

    private void onMaskFirstFrameShown(long enterDelayMs) {
        Slog.d(TAG, "onMaskFirstFrameShown enterDelayMs=" + enterDelayMs);
        mHandler.removeCallbacks(mDeferredEnableBrightnessBoost);
        if (enterDelayMs <= 0) {
            mHandler.post(mDeferredEnableBrightnessBoost);
        } else {
            mHandler.postDelayed(mDeferredEnableBrightnessBoost, enterDelayMs);
        }
    }

    private void runDeferredHideMaskAfterExit() {
        mMaskView.hide();
        mMaskView.stop();
        mMaskView.clearBrightnessCompensationSource();
    }

    private boolean isBrightnessAdjustmentDisabled() {
        try {
            return Settings.System.getInt(mContext.getContentResolver(),
                    SETTINGS_KEY_UDFPS_DISABLE_BRIGHTNESS_ADJUSTMENT, 0) == 1;
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to read brightness-adjustment toggle", t);
            return false;
        }
    }

    private static int readIntSysfs(String path, int def) {
        try {
            byte[] data = Utils.readFile(new File(path));
            if (data == null) return def;
            return Integer.parseInt(new String(data, StandardCharsets.UTF_8).trim());
        } catch (Throwable t) {
            Slog.w(TAG, "Failed reading sysfs int " + path, t);
            return def;
        }
    }

    private static void writeIntSysfs(String path, int value) {
        Utils.writeFile(new File(path), Integer.toString(value).getBytes(StandardCharsets.UTF_8));
    }

    private Integer readIntSysfsStrict(String path) {
        try {
            final byte[] data = Utils.readFile(new File(path));
            if (data == null) return null;
            return Integer.parseInt(new String(data, StandardCharsets.UTF_8).trim());
        } catch (IOException e) {
            Slog.w(TAG, "Failed reading sysfs state " + path, e);
            return null;
        } catch (Throwable t) {
            Slog.w(TAG, "Failed parsing sysfs state " + path, t);
            return null;
        }
    }

    private void updatePressObserver(boolean authSessionActive) {
        if (authSessionActive) {
            startPressObserver();
        } else {
            stopPressObserver();
            if (mSensorPressed) {
                mSensorPressed = false;
            }
        }
    }

    private void startPressObserver() {
        if (mPressObserverRunning) return;
        mHalFpPressStateObserver.startWatching();
        mPressObserverRunning = true;
        mSensorPressed = false;
        mPressStateArmed = false;
        Slog.d(TAG, "startPressObserver");
    }

    private void stopPressObserver() {
        if (!mPressObserverRunning) return;
        mHalFpPressStateObserver.stopWatching();
        mPressObserverRunning = false;
        mPressStateArmed = false;
        mHandler.removeCallbacks(mDeferredPressStateRefresh);
        mHandler.removeCallbacks(mDeferredEnableBrightnessBoost);
        mHandler.removeCallbacks(mDeferredHideMaskAfterExit);
        Slog.d(TAG, "stopPressObserver");
    }
}
