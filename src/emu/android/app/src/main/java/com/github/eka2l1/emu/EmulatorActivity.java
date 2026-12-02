/*
 * Copyright (c) 2020 EKA2L1 Team
 * Copyright (c) 2019 Kharchenko Yury
 *
 * This file is part of EKA2L1 project.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package com.github.eka2l1.emu;

import static com.github.eka2l1.emu.Constants.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.util.SparseIntArray;
import android.util.AtomicFile;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.github.eka2l1.R;
import com.github.eka2l1.applist.AppLaunchInfo;
import com.github.eka2l1.config.ConfigActivity;
import com.github.eka2l1.config.ProfileModel;
import com.github.eka2l1.config.ProfilesManager;
import com.github.eka2l1.config.TextureExtraction;
import com.github.eka2l1.emu.overlay.FixedKeyboard;
import com.github.eka2l1.phone.PhoneModel;
import com.github.eka2l1.phone.PhoneKeyMapActivity;
import com.github.eka2l1.phone.PhoneShellLayout;
import com.github.eka2l1.emu.overlay.OverlayView;
import com.github.eka2l1.emu.overlay.VirtualKeyboard;
import com.github.eka2l1.settings.AppDataStore;
import com.github.eka2l1.settings.KeyMapper;
import com.github.eka2l1.util.LogUtils;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;

public class EmulatorActivity extends AppCompatActivity {
    private static final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    private final ActivityResultLauncher<String[]> permissionsLauncher = registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(),
            this::onPermissionResult);

    private Semaphore permissionsLauncherDone = new Semaphore(0);

    private Toolbar toolbar;
    private OverlayView overlayView;
    private long uid;
    private boolean launched;
    private boolean textureScanReady;
    private TextureExtraction.Task launchTextureExtraction;
    private AlertDialog textureScanDialog;
    private final Runnable launchAfterTextureScan = this::pollTextureExtractionBeforeLaunch;
    private boolean closingSession;
    private boolean resettingSession;
    private boolean surfaceAttached;
    private SurfaceView surfaceView;
    private boolean statusBarEnabled;
    private boolean actionBarEnabled;
    private VirtualKeyboard keyboard;
    private ViewCallbacks inputCallbacks;
    private float displayWidth;
    private float displayHeight;
    private SparseIntArray androidToSymbian;
    private ProfileModel params;
    private MenuItem actionScreenshot;
    private PhoneShellLayout phoneShell;
    private boolean editingControls;
    private int appliedScreenScale = -1;
    private final Rect gameBounds = new Rect();

    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        Intent intent = getIntent();
        Emulator.configureDebugControl(this, intent);
        boolean externalIntent = intent.getBooleanExtra(KEY_APP_IS_SHORTCUT, false) || ACTION_LAUNCH_GAME.equals(intent.getAction())
                || intent.getData() != null;

        boolean launchFromFile = intent.getData() != null;

        if (externalIntent) {
            Emulator.initializeForShortcutLaunch(this);
        }

        AppDataStore dataStore = AppDataStore.getAndroidStore();
        setTheme(dataStore.getString(PREF_THEME, "light"));
        super.onCreate(savedInstanceState);
        // Match the launcher's handset orientation before inflating the shell.
        // Applying it after the first layout produced a visible rotate-then-return
        // flash when an app was opened from a differently oriented screen.
        PhoneModel.applyOrientation(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setContentView(R.layout.activity_emulator);
        overlayView = findViewById(R.id.overlay);
        overlayView.setVisibility(View.GONE);
        phoneShell = findViewById(R.id.emulator_container);
        phoneShell.setFrameEnabled(com.github.eka2l1.phone.PhoneUi.isFrameEnabled());
        phoneShell.setModel(PhoneModel.parse(intent.getStringExtra("phone_shell") != null
                ? intent.getStringExtra("phone_shell") : AppDataStore.getAndroidStore().getString(PhoneModel.PREF, "ULTRA")));
        // The handset keys belong to the guest while an app is running. Android
        // Back opens the contained emulator menu without stealing a game softkey.
        phoneShell.setKeyListener((code, down) -> {
            if (!closingSession) Emulator.pressKey(code, down ? 0 : 1);
        });

        String name;
        String deviceCode;

        if (intent.getData() != null) {
            InputStream inputStream = null;

            try {
                inputStream = getContentResolver().openInputStream(intent.getData());
            } catch (FileNotFoundException e) {
                throw new RuntimeException(e);
            }

            AppLaunchInfo launchInfo = gson.fromJson(new InputStreamReader(inputStream), AppLaunchInfo.class);

            uid = launchInfo.appUid;
            name = launchInfo.appName;
            deviceCode = launchInfo.deviceCode;

            if (name == null || uid == 0) {
                throw new RuntimeException("Invalid launch info");
            }
        } else {
            uid = intent.getLongExtra(KEY_APP_UID, -1);
            name = intent.getStringExtra(KEY_APP_NAME);
            deviceCode = intent.getStringExtra(KEY_DEVICE_CODE);
        }
        String normalizedAppName = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        phoneShell.setNgageGame(intent.getBooleanExtra("ngageGame",
                normalizedAppName.contains("n-gage") || normalizedAppName.contains("ngage")
                        || uid == 0x101fd409L));

        String uidStr = Long.toHexString(uid).toUpperCase();
        File configDir = new File(Emulator.getConfigsDir(), uidStr);
        String defProfile = dataStore.getString(PREF_DEFAULT_PROFILE, null);

        if (externalIntent && (params = ProfilesManager.loadConfig(configDir)) == null) {
            Intent configIntent = new Intent(this, ConfigActivity.class);
            Bundle extras;
            if (launchFromFile) {
                extras = new Bundle();

                extras.putLong(KEY_APP_UID, uid);
                extras.putString(KEY_APP_NAME, name);
                extras.putString(KEY_DEVICE_CODE, deviceCode);
            } else {
                extras = Objects.requireNonNull(intent.getExtras());
            }
            extras.putString(KEY_ACTION, ACTION_EDIT);
            configIntent.putExtras(extras);
            startActivity(configIntent);
            finish();
            return;
        } else {
            params = ProfilesManager.loadConfigOrDefault(configDir, defProfile);
        }

        surfaceView = findViewById(R.id.surface_view);
        surfaceView.setZOrderOnTop(false);
        ViewCallbacks callbacks = new ViewCallbacks(surfaceView);
        inputCallbacks = callbacks;
        surfaceView.setFocusableInTouchMode(true);
        surfaceView.setWillNotDraw(true);
        surfaceView.setOnTouchListener(callbacks);
        overlayView.setOnTouchListener(callbacks);
        overlayView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateScreenSize());
        surfaceView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateScreenSize());
        surfaceView.setOnKeyListener(callbacks);
        surfaceView.getHolder().addCallback(callbacks);
        surfaceView.requestFocus();

        toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);

        boolean wakelockEnabled = dataStore.getBoolean(PREF_KEEP_SCREEN, false);
        if (wakelockEnabled) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        actionBarEnabled = false;
        statusBarEnabled = false;
        if (!actionBarEnabled) {
            getSupportActionBar().hide();
        }

        Emulator.setContext(this);
        EmulatorCamera.setActivity(this);
        EmulatorLocation.setActivity(this);

        if (deviceCode != null) {
            String []availableDevices = Emulator.getDeviceFirmwareCodes();
            for (int id = 0; id < availableDevices.length; id++) {
                if (availableDevices[id].compareToIgnoreCase(deviceCode) == 0) {
                    Emulator.setCurrentDevice(id, true);
                    break;
                }
            }
        }

        setActionBar(name);
        hideSystemUI();

        Display display = ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        displayWidth = display.getWidth();
        displayHeight = display.getHeight();

        androidToSymbian = (params.keyMappings != null) ? params.keyMappings : KeyMapper.getDefaultKeyMap();
        setVirtualKeyboard(uidStr);
        String layoutDevice = deviceCode != null ? deviceCode : Integer.toString(Emulator.getCurrentDevice());
        phoneShell.setGameLayoutKey("native:" + uidStr + ":" + layoutDevice);
        phoneShell.setViewportEditListener(editing -> {
            if (inputCallbacks != null) inputCallbacks.releaseKeys();
            if (editing) finishControlEdit();
            overlayView.setVisibility(!com.github.eka2l1.phone.PhoneUi.isFrameEnabled() && !editing
                    ? View.VISIBLE : View.GONE);
            updateScreenSize();
            invalidateOptionsMenu();
        });
        refreshGamePresentation();

        com.github.eka2l1.phone.PhoneUi.useDisplayCutout(this);

        applyGameScreenParams();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUI();
        } else if (inputCallbacks != null) {
            inputCallbacks.releaseKeys();
            if (phoneShell != null) phoneShell.releaseKeys();
        }
    }

    @Override
    public void openOptionsMenu() {
        com.github.eka2l1.phone.PhoneUi.showOptions(this);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (closingSession) return true;
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (actionBarEnabled) {
                showExitConfirmation();
            } else {
                openOptionsMenu();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void setTheme(String theme) {
        if (theme.equals("dark")) {
            setTheme(R.style.AppTheme_NoActionBar);
        } else {
            setTheme(R.style.AppTheme_Light_NoActionBar);
        }
    }

    private void showExitConfirmation() {
        AlertDialog.Builder alertBuilder = new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this);
        alertBuilder.setTitle(R.string.confirmation_required)
                .setMessage(R.string.force_close_confirmation)
                .setPositiveButton(android.R.string.ok, (d, w) -> Emulator.exitInstance())
                .setNegativeButton(android.R.string.cancel, null);
        alertBuilder.create().show();
    }

    /** Detach the old frame first; keep the handset visible until reset finishes. */
    public void closeSession() {
        if (closingSession || isFinishing()) return;
        if (phoneShell != null) phoneShell.releaseKeys();
        if (inputCallbacks != null) inputCallbacks.releaseKeys();
        closingSession = true;
        stopLaunchTextureExtraction();
        Emulator.closeInputDialog();
        if (surfaceView != null) surfaceView.setVisibility(View.INVISIBLE);
        if (!surfaceAttached) resetClosedSession();
    }

    /** Scan installed resources before launching the selected guest application. */
    private void requestAppLaunch() {
        if (closingSession || launched || isFinishing() || isDestroyed()) return;
        if (!textureScanReady && launchTextureExtraction == null) {
            AppDataStore settings = AppDataStore.getAppStore(
                    Long.toHexString(uid).toUpperCase(java.util.Locale.ROOT));
            if (settings.getBoolean("texture-dump", false)) {
                String root = settings.getString("texture-pack-path", "").trim();
                if (root.isEmpty()) root = Emulator.getDefaultTexturePackPath();
                launchTextureExtraction = TextureExtraction.getInstance().start(uid, root,
                        Emulator.getCurrentDevice());
                textureScanDialog = new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this)
                        .setTitle(R.string.pref_texture_scan_before_launch)
                        .setMessage(R.string.pref_texture_scan_running)
                        .setNegativeButton(R.string.pref_texture_scan_skip, null)
                        .setOnCancelListener(dialog -> closeSession())
                        .create();
                textureScanDialog.setOnShowListener(dialog ->
                        textureScanDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(button -> {
                            launchTextureExtraction.cancel();
                            button.setEnabled(false);
                            textureScanDialog.setMessage(getString(R.string.pref_texture_scan_cancelling));
                        }));
                textureScanDialog.show();
            } else {
                // Off by default: no task, resource walk, or progress window.
                textureScanReady = true;
            }
        }
        if (textureScanReady) {
            if (surfaceAttached) {
                launched = true;
                Emulator.launchApp((int) uid);
            }
        } else {
            surfaceView.removeCallbacks(launchAfterTextureScan);
            surfaceView.post(launchAfterTextureScan);
        }
    }

    private void pollTextureExtractionBeforeLaunch() {
        if (closingSession || isFinishing() || isDestroyed()) return;
        if (launchTextureExtraction != null && !launchTextureExtraction.isFinished()) {
            surfaceView.postDelayed(launchAfterTextureScan, 250);
            return;
        }
        textureScanReady = true;
        if (textureScanDialog != null) {
            textureScanDialog.dismiss();
            textureScanDialog = null;
        }
        if (launchTextureExtraction != null) {
            long[] result = launchTextureExtraction.getResult();
            boolean validResult = result != null && result.length >= Emulator.TEXTURE_SCAN_RESULT_LENGTH;
            int status = validResult ? (int) result[Emulator.TEXTURE_SCAN_STATUS]
                    : Emulator.TEXTURE_SCAN_STATUS_ERROR;
            if (launchTextureExtraction.getFailure() != null
                    || (!validResult && !launchTextureExtraction.isCancellationRequested())
                    || (validResult && status != Emulator.TEXTURE_SCAN_STATUS_OK
                    && status != Emulator.TEXTURE_SCAN_STATUS_CANCELLED)) {
                int message = status == Emulator.TEXTURE_SCAN_STATUS_NO_PACKAGE
                        ? R.string.pref_texture_scan_no_package
                        : status == Emulator.TEXTURE_SCAN_STATUS_NO_RECOGNIZED_FILES
                        ? R.string.pref_texture_scan_no_images
                        : status == Emulator.TEXTURE_SCAN_STATUS_BUDGET_EXHAUSTED
                        ? R.string.pref_texture_scan_limited
                        : status == Emulator.TEXTURE_SCAN_STATUS_UNSUPPORTED_RESOURCES
                        ? R.string.pref_texture_scan_unsupported : R.string.pref_texture_scan_failed;
                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            }
        }
        requestAppLaunch();
    }

    private void stopLaunchTextureExtraction() {
        if (surfaceView != null) surfaceView.removeCallbacks(launchAfterTextureScan);
        if (launchTextureExtraction != null && !launchTextureExtraction.isFinished()) {
            launchTextureExtraction.cancel();
        }
        if (textureScanDialog != null) {
            textureScanDialog.dismiss();
            textureScanDialog = null;
        }
    }

    @Override
    protected void onPause() {
        if (inputCallbacks != null) inputCallbacks.releaseKeys();
        if (phoneShell != null) phoneShell.releaseKeys();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (inputCallbacks != null) inputCallbacks.releaseKeys();
        if (phoneShell != null) phoneShell.releaseKeys();
        if (keyboard != null) {
            if (!(keyboard instanceof FixedKeyboard)) keyboard.setLayoutEditMode(VirtualKeyboard.LAYOUT_EOF);
            keyboard.dispose();
        }
        stopLaunchTextureExtraction();
        super.onDestroy();
    }

    private void resetClosedSession() {
        if (resettingSession) return;
        resettingSession = true;
        new Thread(() -> {
            boolean closed = Emulator.closeSessionNative();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (closed) {
                    Emulator.debugCloseApp();
                    overridePendingTransition(0, 0);
                } else {
                    new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this)
                            .setTitle(R.string.error)
                            .setMessage("游戏状态清理失败，请重启模拟器后重试。")
                            .setPositiveButton(android.R.string.ok, null).show();
                }
            });
        }, "Close guest session").start();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        MenuInflater inflater = getMenuInflater();
        inflater.inflate(R.menu.emulator, menu);
        menu.add(0, R.id.action_frame_mode, 0, R.string.frame_mode);
        menu.add(0, R.id.action_viewport_edit, 1, R.string.viewport_edit);
        menu.add(0, R.id.action_controls_edit, 2, R.string.controls_edit);
        menu.add(0, R.id.action_controls_navigation, 3, R.string.controls_navigation);
        menu.add(0, R.id.action_controls_opacity, 4, R.string.controls_opacity);
        menu.add(0, R.id.action_controls_finish, 5, R.string.controls_finish);
        menu.add(0,R.id.action_phone_orientation,6,"屏幕方向");
        menu.add(0,R.id.action_phone_keys,1,"机身按键映射");
        if (keyboard != null && !(keyboard instanceof FixedKeyboard)) {
            inflater.inflate(R.menu.emulator_keys, menu);
        } else if (keyboard instanceof FixedKeyboard) {
            inflater.inflate(R.menu.emulator_fixed_keys, menu);
            menu.findItem(R.id.action_show_edit).setChecked(params.vkShowEditKey);
        }
        actionScreenshot = menu.findItem(R.id.action_screenshot);
        if (!getSupportActionBar().isShowing()) {
            actionScreenshot.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        }
        return super.onCreateOptionsMenu(menu);
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        boolean frameless = !com.github.eka2l1.phone.PhoneUi.isFrameEnabled();
        for (int id : new int[]{R.id.action_viewport_edit, R.id.action_controls_edit,
                R.id.action_controls_navigation, R.id.action_controls_opacity, R.id.action_controls_finish}) {
            MenuItem item = menu.findItem(id);
            if (item != null) item.setVisible(frameless);
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_frame_mode) {
            finishControlEdit();
            if (phoneShell.isViewportEditing()) phoneShell.finishViewportEditor(true);
            com.github.eka2l1.phone.PhoneUi.chooseFrameMode(this, this::refreshGamePresentation);
            return true;
        }
        if (id == R.id.action_viewport_edit) {
            finishControlEdit();
            phoneShell.showViewportEditor();
            return true;
        }
        if (id == R.id.action_controls_edit) { beginControlEdit(VirtualKeyboard.LAYOUT_CONTROL_EDITOR); return true; }
        if (id == R.id.action_controls_finish) { finishControlEdit(); return true; }
        if (id == R.id.action_controls_navigation) { showNavigationDialog(); return true; }
        if (id == R.id.action_controls_opacity) { showOpacityDialog(); return true; }
        if(id==R.id.action_phone_orientation){com.github.eka2l1.phone.PhoneUi.chooseOrientation(this);return true;}
        if(id==R.id.action_phone_keys){startActivity(new Intent(this, PhoneKeyMapActivity.class));return true;}
        if (id == R.id.action_exit) {
            showExitConfirmation();
        } else if (id == R.id.action_save_log) {
            saveLog();
        } else if (id == R.id.action_screenshot) {
            saveScreenshot();
        } else if (id == R.id.action_show_edit && keyboard instanceof FixedKeyboard) {
            params.vkShowEditKey = !item.isChecked();
            item.setChecked(params.vkShowEditKey);
            ((FixedKeyboard) keyboard).setEditKeyVisible(params.vkShowEditKey);
            ProfilesManager.saveConfig(params);
            return true;
        } else if (keyboard != null) {
            handleVkOptions(id);
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        EmulatorCamera.handleOrientationChangeForAllInstances();
        super.onConfigurationChanged(newConfig);
    }

    private void saveLog() {
        try {
            LogUtils.writeLog();
            Toast.makeText(this, R.string.log_saved, Toast.LENGTH_SHORT).show();
        } catch (IOException e) {
            e.printStackTrace();
            Toast.makeText(this, R.string.error, Toast.LENGTH_SHORT).show();
        }
    }

    private void saveScreenshot() {
        String destDir = Emulator.getScreenshotDir();
        File destDirFile = new File(destDir);

        if (!destDirFile.exists()) {
            destDirFile.mkdirs();
        }

        SimpleDateFormat fileNameDateFormat = new SimpleDateFormat("yyyyMMdd-hhmmss");
        String fileName = destDir + getString(R.string.screenshot) + "_" +  getSupportActionBar().getTitle() + "_" + fileNameDateFormat.format(new Date()) + ".png";

        if (Emulator.saveScreenshotTo(fileName)) {
            Toast.makeText(this, getString(R.string.take_screenshot_success, fileName), Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, R.string.take_screenshot_fail, Toast.LENGTH_LONG).show();
        }
    }

    private void handleVkOptions(int id) {
        if (id == R.id.action_layout_edit_mode) {
            beginControlEdit(VirtualKeyboard.LAYOUT_KEYS);
            Toast.makeText(this, R.string.layout_edit_mode,
                    Toast.LENGTH_SHORT).show();
        } else if (id == R.id.action_layout_scale_mode) {
            beginControlEdit(VirtualKeyboard.LAYOUT_SCALES);
            Toast.makeText(this, R.string.layout_scale_mode,
                    Toast.LENGTH_SHORT).show();
        } else if (id == R.id.action_layout_edit_finish) {
            finishControlEdit();
            Toast.makeText(this, R.string.layout_edit_finished,
                    Toast.LENGTH_SHORT).show();
        } else if (id == R.id.action_layout_switch) {
            showSetLayoutDialog();
        } else if (id == R.id.action_hide_buttons) {
            showHideButtonDialog();
        } else if (id == R.id.action_letter_keys) {
            showLetterKeysDialog();
        }
    }

    private void refreshGamePresentation() {
        if (inputCallbacks != null) inputCallbacks.releaseKeys();
        if (phoneShell == null || overlayView == null) return;
        phoneShell.releaseKeys();
        boolean frame = com.github.eka2l1.phone.PhoneUi.isFrameEnabled();
        phoneShell.setFrameEnabled(frame);
        overlayView.setVisibility(!frame && !phoneShell.isViewportEditing() ? View.VISIBLE : View.GONE);
        overlayView.post(this::updateScreenSize);
        invalidateOptionsMenu();
    }

    private boolean ensureEditableControls() {
        if (com.github.eka2l1.phone.PhoneUi.isFrameEnabled()) {
            Toast.makeText(this, R.string.controls_frameless_required, Toast.LENGTH_SHORT).show();
            return false;
        }
        File gameConfigDir = new File(Emulator.getConfigsDir(),
                Long.toHexString(uid).toUpperCase(java.util.Locale.ROOT));
        if (!gameConfigDir.isDirectory() && !gameConfigDir.mkdirs() && !gameConfigDir.isDirectory()) {
            Toast.makeText(this, R.string.error, Toast.LENGTH_LONG).show();
            return false;
        }
        if (phoneShell != null && phoneShell.isViewportEditing()) phoneShell.finishViewportEditor(true);
        if (keyboard instanceof FixedKeyboard) {
            if (inputCallbacks != null) inputCallbacks.releaseKeys();
            params.vkType = VirtualKeyboard.CUSTOMIZABLE_TYPE;
            ProfilesManager.saveConfig(params);
            setVirtualKeyboard(Long.toHexString(uid).toUpperCase(java.util.Locale.ROOT));
            invalidateOptionsMenu();
            updateScreenSize();
        }
        return keyboard != null;
    }

    private void beginControlEdit(int mode) {
        if (!ensureEditableControls()) return;
        if (inputCallbacks != null) inputCallbacks.releaseKeys();
        editingControls = true;
        if (mode == VirtualKeyboard.LAYOUT_CONTROL_EDITOR) keyboard.showControlEditor();
        else keyboard.setLayoutEditMode(mode);
        updateScreenSize();
    }

    private void finishControlEdit() {
        if (inputCallbacks != null) inputCallbacks.releaseKeys();
        if (keyboard != null && !(keyboard instanceof FixedKeyboard)) {
            keyboard.setLayoutEditMode(VirtualKeyboard.LAYOUT_EOF);
        }
        editingControls = false;
        updateScreenSize();
    }

    private void showNavigationDialog() {
        if (!ensureEditableControls()) return;
        new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this)
                .setTitle(R.string.controls_navigation)
                .setSingleChoiceItems(new String[]{getString(R.string.controls_dpad), getString(R.string.controls_joystick)},
                        keyboard.getNavigationMode(), (dialog, mode) -> {
                            if (inputCallbacks != null) inputCallbacks.releaseKeys();
                            keyboard.setNavigationMode(mode);
                            finishControlEdit();
                            dialog.dismiss();
                        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void showOpacityDialog() {
        if (!ensureEditableControls()) return;
        int originalAlpha = keyboard.getAlpha();
        SeekBar opacity = new SeekBar(this);
        opacity.setMax(255);
        opacity.setProgress(originalAlpha);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        opacity.setPadding(padding, padding, padding, padding);
        opacity.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                keyboard.setAlpha(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this)
                .setTitle(R.string.controls_opacity).setView(opacity)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    params.vkAlpha = keyboard.getAlpha();
                    ProfilesManager.saveConfig(params);
                    finishControlEdit();
                }).setNegativeButton(android.R.string.cancel, (dialog, which) -> keyboard.setAlpha(originalAlpha))
                .setOnCancelListener(dialog -> keyboard.setAlpha(originalAlpha)).show();
    }

    private void showSetLayoutDialog() {
        AlertDialog.Builder builder = new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this)
                .setTitle(R.string.layout_switch)
                .setSingleChoiceItems(keyboard.getLayoutNames(), -1,
                        (dialogInterface, i) -> keyboard.setLayout(i))
                .setPositiveButton(android.R.string.ok, null);
        builder.show();
    }

    private void showHideButtonDialog() {
        AlertDialog.Builder builder = new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this)
                .setTitle(R.string.hide_buttons)
                .setMultiChoiceItems(keyboard.getKeyNames(), keyboard.getKeyVisibility(),
                        (dialogInterface, i, b) -> keyboard.setPhoneKeyHidden(i, b))
                .setPositiveButton(android.R.string.ok, null);
        builder.show();
    }

    private void showLetterKeysDialog() {
        AlertDialog.Builder builder = new com.github.eka2l1.phone.PhoneDialogs.SupportBuilder(this)
                .setTitle(R.string.letter_keys)
                .setMultiChoiceItems(keyboard.getLetterKeyNames(), keyboard.getLetterKeysShown(),
                        (dialogInterface, i, b) -> keyboard.setLetterKeyShown(i, b))
                .setPositiveButton(android.R.string.ok, null);
        builder.show();
    }

    private void setActionBar(String title) {
        ActionBar actionBar = Objects.requireNonNull(getSupportActionBar());
        LinearLayout.LayoutParams layoutParams = (LinearLayout.LayoutParams) toolbar.getLayoutParams();
        actionBar.setTitle(title);
        layoutParams.height = (int) (getToolBarHeight() / 1.5);
    }

    private int getToolBarHeight() {
        int[] attrs = new int[]{android.R.attr.actionBarSize};
        TypedArray ta = obtainStyledAttributes(attrs);
        int toolBarHeight = ta.getDimensionPixelSize(0, -1);
        ta.recycle();
        return toolBarHeight;
    }

    private void setVirtualKeyboard(String appDirName) {
        if (keyboard != null) keyboard.dispose();
        int vkType = params.vkType;
        if (vkType == VirtualKeyboard.CUSTOMIZABLE_TYPE) {
            keyboard = new VirtualKeyboard(this);
        } else if (vkType == VirtualKeyboard.PHONE_DIGITS_TYPE) {
            keyboard = new FixedKeyboard(this);
        } else {
            keyboard = new FixedKeyboard(this);
        }
        keyboard.setHideDelay(params.vkHideDelay);
        if (keyboard instanceof FixedKeyboard) {
            ((FixedKeyboard) keyboard).setEditKeyVisible(params.vkShowEditKey);
        }
        keyboard.setHasHapticFeedback(params.vkFeedback);
        keyboard.setButtonShape(params.vkButtonShape);
        int vkAlpha = Math.max(0, Math.min(255, params.vkAlpha)) << 24;
        keyboard.setColor(VirtualKeyboard.BACKGROUND, vkAlpha | (params.vkBgColor & 0xFFFFFF));
        keyboard.setColor(VirtualKeyboard.FOREGROUND, vkAlpha | (params.vkFgColor & 0xFFFFFF));
        keyboard.setColor(VirtualKeyboard.BACKGROUND_SELECTED, vkAlpha | (params.vkBgColorSelected & 0xFFFFFF));
        keyboard.setColor(VirtualKeyboard.FOREGROUND_SELECTED, vkAlpha | (params.vkFgColorSelected & 0xFFFFFF));
        keyboard.setColor(VirtualKeyboard.OUTLINE, vkAlpha | (params.vkOutlineColor & 0xFFFFFF));

        File keyLayoutFile = new File(Emulator.getConfigsDir(),
                appDirName + Emulator.APP_KEY_LAYOUT_FILE);
        if (keyLayoutFile.exists() || new File(keyLayoutFile.getPath() + ".bak").exists()) {
            try (FileInputStream fis = new AtomicFile(keyLayoutFile).openRead();
                 DataInputStream dis = new DataInputStream(fis)) {
                keyboard.readLayout(dis);
            } catch (IOException ioe) {
                ioe.printStackTrace();
            }
        }

        overlayView.setOverlay(keyboard);
        keyboard.setView(overlayView);

        keyboard.setLayoutListener(vk -> {
            AtomicFile storage = new AtomicFile(keyLayoutFile);
            FileOutputStream output = null;
            try {
                File parent = keyLayoutFile.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                    throw new IOException("Unable to create keyboard layout directory");
                }
                output = storage.startWrite();
                DataOutputStream dos = new DataOutputStream(output);
                vk.writeLayout(dos);
                dos.flush();
                storage.finishWrite(output);
            } catch (IOException ioe) {
                storage.failWrite(output);
                ioe.printStackTrace();
            }
        });
    }

    private void hideSystemUI() {
        int flags = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        if (!statusBarEnabled) {
            flags |= View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_FULLSCREEN;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    private void showSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
    }

    private void applyGameScreenParams() {
        if (phoneShell == null) return;
        int scale = !phoneShell.isFrameEnabled() && phoneShell.hasViewportLayout() ? 2 : 1;
        if (scale != appliedScreenScale) {
            Emulator.setScreenParams(0xff000000, 100, scale, 2, "", 0, true);
            appliedScreenScale = scale;
        }
    }

    private void updateScreenSize() {
        if (surfaceView == null || overlayView == null || inputCallbacks == null) return;
        applyGameScreenParams();
        FrameLayout root = findViewById(R.id.emulator_frame);
        int width = root.getWidth(), height = root.getHeight();
        if (width <= 0 || height <= 0 || surfaceView.getWidth() <= 0 || surfaceView.getHeight() <= 0) return;
        gameBounds.set(0, 0, surfaceView.getWidth(), surfaceView.getHeight());
        root.offsetDescendantRectToMyCoords(surfaceView, gameBounds);
        overlayView.setTargetBounds(new Rect(0, 0, width, height));
        if (keyboard != null) {
            keyboard.resize(new RectF(0, 0, width, height), new RectF(gameBounds));
        }
        inputCallbacks.touchRouter.configure(gameBounds.left, gameBounds.top,
                gameBounds.width(), gameBounds.height(), surfaceView.getWidth(), surfaceView.getHeight(),
                params != null && params.touchInput,
                keyboard != null && overlayView.getVisibility() == View.VISIBLE, editingControls);
        overlayView.invalidate();
    }

    private int convertAndroidKeyCode(int keyCode) {
        return androidToSymbian.get(keyCode, Integer.MAX_VALUE);
    }

    private void onPermissionResult(Map<String, Boolean> status) {
        permissionsLauncherDone.release();
    }

    public void requestPermissionsAndWait(String[] permissions) throws InterruptedException {
        runOnUiThread(() -> permissionsLauncher.launch(permissions));
        permissionsLauncherDone.acquire();
    }

    private class ViewCallbacks implements View.OnTouchListener, SurfaceHolder.Callback, SurfaceHolder.Callback2, View.OnKeyListener {
        private final View view;
        private final FrameLayout rootView;
        private final SparseIntArray heldKeys = new SparseIntArray();
        private final GameTouchRouter touchRouter = new GameTouchRouter(new GameTouchRouter.Controls() {
            @Override public boolean press(int id, float x, float y) {
                if (keyboard == null) return false;
                keyboard.show();
                return keyboard.pointerPressed(id, x, y);
            }
            @Override public void move(int id, float x, float y) {
                if (keyboard != null) keyboard.pointerDragged(id, x, y);
            }
            @Override public void release(int id, float x, float y) {
                if (keyboard != null) keyboard.pointerReleased(id, x, y);
            }
            @Override public void cancel() {
                if (keyboard != null) keyboard.releaseKeys();
            }
        }, (action, id, x, y, pressure) -> Emulator.touchScreen(x, y, pressure, action, id));

        private void releaseKeys() {
            for (int i = 0; i < heldKeys.size(); i++) {
                Emulator.pressKey(heldKeys.valueAt(i), 1);
            }
            heldKeys.clear();
            touchRouter.cancel();
            if (keyboard != null) {
                keyboard.releaseKeys();
            }
        }

        public ViewCallbacks(View view) {
            this.view = view;
            rootView = ((Activity) view.getContext()).findViewById(R.id.emulator_frame);
        }

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            // Ignore it
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (closingSession) return;
            displayWidth = width;
            displayHeight = height;
            updateScreenSize();

            Emulator.surfaceChanged(holder.getSurface(), width, height);
            surfaceAttached = true;
            requestAppLaunch();
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            releaseKeys();
            if (surfaceAttached) Emulator.surfaceDestroyed();
            surfaceAttached = false;
            if (closingSession) resetClosedSession();
        }

        @Override
        public boolean onKey(View v, int keyCode, KeyEvent event) {
            switch (event.getAction()) {
                case KeyEvent.ACTION_DOWN:
                    return onKeyDown(keyCode, event);
                case KeyEvent.ACTION_UP:
                    return onKeyUp(keyCode, event);
            }
            return false;
        }

        public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (closingSession) return true;
            int scan = convertAndroidKeyCode(keyCode);
            if (scan == Integer.MAX_VALUE) {
                return false;
            }
            if (event.getRepeatCount() == 0 && heldKeys.indexOfKey(keyCode) < 0) {
                boolean alreadyHeld = heldKeys.indexOfValue(scan) >= 0;
                heldKeys.put(keyCode, scan);
                if (!alreadyHeld && (keyboard == null || !keyboard.keyPressed(scan))) {
                    Emulator.pressKey(scan, 0);
                }
            }
            return true;
        }

        public boolean onKeyUp(int keyCode, KeyEvent event) {
            int scan = heldKeys.get(keyCode, Integer.MAX_VALUE);
            if (scan == Integer.MAX_VALUE) {
                return false;
            }
            heldKeys.delete(keyCode);
            if (heldKeys.indexOfValue(scan) < 0 && (keyboard == null || !keyboard.keyReleased(scan))) {
                Emulator.pressKey(scan, 1);
            }
            return true;
        }

        private float inputX(View source, float x) {
            return source == overlayView ? x
                    : gameBounds.left + x * gameBounds.width() / Math.max(1, surfaceView.getWidth());
        }

        private float inputY(View source, float y) {
            return source == overlayView ? y
                    : gameBounds.top + y * gameBounds.height() / Math.max(1, surfaceView.getHeight());
        }

        @Override
        @SuppressLint("ClickableViewAccessibility")
        public boolean onTouch(View v, MotionEvent event) {
            if (closingSession) return true;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_CANCEL:
                    touchRouter.cancel();
                    return true;
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN: {
                    int index = event.getActionIndex();
                    touchRouter.press(event.getPointerId(index), inputX(v, event.getX(index)),
                            inputY(v, event.getY(index)), event.getPressure(index));
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    for (int h = 0; h < event.getHistorySize(); h++) {
                        for (int p = 0; p < event.getPointerCount(); p++) {
                            touchRouter.move(event.getPointerId(p), inputX(v, event.getHistoricalX(p, h)),
                                    inputY(v, event.getHistoricalY(p, h)), event.getHistoricalPressure(p, h));
                        }
                    }
                    for (int p = 0; p < event.getPointerCount(); p++) {
                        touchRouter.move(event.getPointerId(p), inputX(v, event.getX(p)),
                                inputY(v, event.getY(p)), event.getPressure(p));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP: {
                    int index = event.getActionIndex();
                    touchRouter.release(event.getPointerId(index), inputX(v, event.getX(index)),
                            inputY(v, event.getY(index)));
                    if (event.getActionMasked() == MotionEvent.ACTION_UP && keyboard != null) keyboard.hide();
                    return true;
                }
                default:
                    return false;
            }
        }

        @Override
        public void surfaceRedrawNeeded(SurfaceHolder surfaceHolder) {
            if (!closingSession && surfaceAttached) Emulator.surfaceRedrawNeeded();
        }
    }
}
