/*
 * Copyright 2012 Kulikov Dmitriy
 * Copyright 2015-2016 Nickolay Savchenko
 * Copyright 2018-2019 Nikita Shakarun
 * Copyright 2019-2026 Yury Kharchenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ru.playsoftware.j2meloader.config;

import static ru.playsoftware.j2meloader.util.Constants.ACTION_EDIT;
import static ru.playsoftware.j2meloader.util.Constants.ACTION_EDIT_PROFILE;
import static ru.playsoftware.j2meloader.util.Constants.KEY_MIDLET_NAME;
import static ru.playsoftware.j2meloader.util.Constants.PREF_DEFAULT_PROFILE;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.text.Editable;
import android.text.InputFilter;
import android.text.Spanned;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.ListPopupWindow;
import androidx.appcompat.widget.TooltipCompat;
import androidx.core.widget.TextViewCompat;
import androidx.preference.PreferenceManager;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

import javax.microedition.shell.MicroActivity;
import javax.microedition.lcdui.TextureOptions;
import javax.microedition.util.ContextHolder;

import kotlin.io.FilesKt;
import ru.playsoftware.j2meloader.R;
import ru.playsoftware.j2meloader.config.model.Size;
import ru.playsoftware.j2meloader.databinding.JlmodActivityConfigBinding;
import ru.playsoftware.j2meloader.settings.KeyMapperActivity;
import ru.playsoftware.j2meloader.util.FileUtils;
import ru.playsoftware.j2meloader.util.ViewUtils;
import ru.woesss.util.TextUtils;
import yuku.ambilwarna.AmbilWarnaDialog;

public class ConfigActivity extends AppCompatActivity implements View.OnClickListener, ShaderTuneAlert.Callback {
	private static final String TAG = ConfigActivity.class.getSimpleName();

	private final ArrayList<Size> screenPresets = new ArrayList<>();
	private final ArrayList<int[]> fontPresetValues = new ArrayList<>();
	private final ArrayList<String> fontPresetTitles = new ArrayList<>();

	private File keylayoutFile;
	private File dataDir;
	private ProfileModel params;
	private boolean isProfile;
	private Display display;
	private File configDir;
	private String defProfile;
	private ArrayList<ShaderInfo> shaders;
	private String workDir;
	private boolean needShow;
	private boolean ekaEmbeddedConfig;
	private TextureOptions textureOptions;
	private File textureGameDir;
	private javax.microedition.lcdui.TextureResources.ScanHandle textureScan;
	private android.widget.TextView textureScanStatus;
	private android.widget.Button textureScanButton;
	private boolean textureSettingsInitialized;
	private final android.os.Handler textureScanHandler = new android.os.Handler(android.os.Looper.getMainLooper());
	private Switch textureDumpSwitch;
	private Switch textureReplaceSwitch;
	private Switch ekaFilterSwitch;
	private Spinner ekaFilterSpinner;
	private JlmodActivityConfigBinding binding;

	@Override
	public void onCreate(@Nullable Bundle savedInstanceState) {
		boolean ekaHost = isEmbeddedInEka2l1();
		if (ekaHost) setTheme(R.style.jlmod_AppTheme_Phone);
		super.onCreate(savedInstanceState);
		applyHostOrientation();
		Intent intent = getIntent();
		String action = intent.getAction();
		isProfile = ACTION_EDIT_PROFILE.equals(action);
		needShow = isProfile || ACTION_EDIT.equals(action);
		String path = intent.getDataString();
		if (path == null) {
			needShow = false;
			finish();
			return;
		}
		if (isProfile) {
			setResult(RESULT_OK, new Intent().setData(intent.getData()));
			configDir = new File(Config.getProfilesDir(), path);
			workDir = Config.getEmulatorDir();
			setTitle(path);
		} else {
			setTitle(intent.getStringExtra(KEY_MIDLET_NAME));
			File appDir = new File(path);
			File convertedDir = appDir.getParentFile();
			if (!appDir.isDirectory() || convertedDir == null
					|| (workDir = convertedDir.getParent()) == null) {
				needShow = false;
				String storageName = "";
				if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
					StorageManager sm = (StorageManager) getSystemService(STORAGE_SERVICE);
					if (sm != null) {
						StorageVolume storageVolume = sm.getStorageVolume(appDir);
						if (storageVolume != null) {
							String desc = storageVolume.getDescription(this);
							if (desc != null) {
								storageName = "\"" + desc + "\" ";
							}
						}
					}
				}
				new AlertDialog.Builder(this)
						.setTitle(R.string.jlmod_error)
						.setMessage(getString(R.string.jlmod_err_missing_app, storageName))
						.setPositiveButton(R.string.jlmod_exit, (d, w) -> finish())
						.setCancelable(false)
						.show();
				return;
			}
			dataDir = new File(workDir + Config.MIDLET_DATA_DIR + appDir.getName());
			dataDir.mkdirs();
			configDir = new File(workDir + Config.MIDLET_CONFIGS_DIR + appDir.getName());
		}
		configDir.mkdirs();

		defProfile = PreferenceManager.getDefaultSharedPreferences(getApplicationContext())
				.getString(PREF_DEFAULT_PROFILE, null);
		loadConfig();
		if (!params.isNew && !needShow) {
			startMIDlet();
			return;
		}
		loadKeyLayout();
		binding = JlmodActivityConfigBinding.inflate(getLayoutInflater());
		ekaEmbeddedConfig = ekaHost && !isProfile;
		setContentView(ekaEmbeddedConfig ? wrapHostContent(binding.getRoot()) : binding.getRoot());
		if (ekaEmbeddedConfig) simplifyEmbeddedSettings();
		getSupportActionBar().setDisplayHomeAsUpEnabled(true);
		display = getWindowManager().getDefaultDisplay();

		fillScreenSizePresets(display.getWidth(), display.getHeight());

		addFontSizePreset("128 x 128", 9, 13, 15);
		addFontSizePreset("128 x 160", 13, 15, 20);
		addFontSizePreset("176 x 220", 15, 18, 22);
		addFontSizePreset("240 x 320", 18, 22, 26);

		binding.cbLockAspect.setOnCheckedChangeListener(this::onLockAspectChanged);
		binding.cmdScreenSizePresets.setOnClickListener(this::showScreenPresets);
		binding.cmdSwapSizes.setOnClickListener(this);
		binding.cmdAddToPreset.setOnClickListener(v -> addResolutionToPresets());
		binding.cmdFontSizePresets.setOnClickListener(this);
		binding.cmdScreenBack.setOnClickListener(this);
		binding.cmdKeyMappings.setOnClickListener(this);
		binding.cmdVKBack.setOnClickListener(this);
		binding.cmdVKFore.setOnClickListener(this);
		binding.cmdVKSelBack.setOnClickListener(this);
		binding.cmdVKSelFore.setOnClickListener(this);
		binding.cmdVKOutline.setOnClickListener(this);
		binding.btEncoding.setOnClickListener(this::showCharsetPicker);
		binding.btShaderTune.setOnClickListener(this::showShaderSettings);
		binding.tfScaleRatioValue.addTextChangedListener(new TextWatcher() {
			@Override
			public void beforeTextChanged(CharSequence s, int start, int count, int after) {
			}

			@Override
			public void onTextChanged(CharSequence s, int start, int before, int count) {
				int length = s.length();
				if (length > 4) {
					int st = Math.min(start + count, 4);
					int end = st + length - 4;
					binding.tfScaleRatioValue.getText().delete(st, end);
				}
			}

			@Override
			public void afterTextChanged(Editable s) {
				if (s.length() == 0) return;
				try {
					int progress = Integer.parseInt(s.toString());
					if (progress > 1000) {
						s.replace(0, s.length(), "1000");
					}
				} catch (NumberFormatException e) {
					s.clear();
				}
			}
		});
		binding.spGraphicsMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
			@Override
			public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
				switch (position) {
					case 0, 3 -> {
						binding.cxParallel.setVisibility(View.VISIBLE);
						binding.shaderContainer.setVisibility(View.GONE);
					}
					case 1 -> {
						binding.cxParallel.setVisibility(View.GONE);
						binding.shaderContainer.setVisibility(View.VISIBLE);
						initShaderSpinner();
					}
					case 2 -> {
						binding.cxParallel.setVisibility(View.GONE);
						binding.shaderContainer.setVisibility(View.GONE);
					}
				}
			}

			@Override
			public void onNothingSelected(AdapterView<?> parent) {
			}
		});
		binding.spShader.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
			@Override
			public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
				ShaderInfo item = (ShaderInfo) parent.getItemAtPosition(position);
				ShaderInfo.Setting[] settings = item.settings;
				float[] values = item.values;
				if (values == null) {
					for (int i = 0; i < 4; i++) {
						if (settings[i] != null) {
							if (values == null) {
								values = new float[4];
							}
							values[i] = settings[i].def;
						}
					}
				}
				if (values == null) {
					binding.btShaderTune.setVisibility(View.GONE);
				} else {
					item.values = values;
					binding.btShaderTune.setVisibility(View.VISIBLE);
				}
			}

			@Override
			public void onNothingSelected(AdapterView<?> parent) {
			}
		});
		binding.cxIsShowKeyboard.setOnClickListener((b) -> {
			View.OnLayoutChangeListener onLayoutChangeListener = new View.OnLayoutChangeListener() {
				@Override
				public void onLayoutChange(View v, int left, int top, int right, int bottom, int oldLeft, int oldTop, int oldRight, int oldBottom) {
					View focus = binding.getRoot().findFocus();
					if (focus != null) focus.clearFocus();
					v.scrollTo(0, binding.rootConfigInput.getTop());
					v.removeOnLayoutChangeListener(this);
				}
			};
			binding.getRoot().addOnLayoutChangeListener(onLayoutChangeListener);
			binding.groupVkConfig.setVisibility(binding.cxIsShowKeyboard.isChecked() ? View.VISIBLE : View.GONE);
		});
		binding.tfScreenBack.addTextChangedListener(new ColorTextWatcher(binding.tfScreenBack));
		binding.tfVKFore.addTextChangedListener(new ColorTextWatcher(binding.tfVKFore));
		binding.tfVKBack.addTextChangedListener(new ColorTextWatcher(binding.tfVKBack));
		binding.tfVKSelFore.addTextChangedListener(new ColorTextWatcher(binding.tfVKSelFore));
		binding.tfVKSelBack.addTextChangedListener(new ColorTextWatcher(binding.tfVKSelBack));
		binding.tfVKOutline.addTextChangedListener(new ColorTextWatcher(binding.tfVKOutline));
		TooltipCompat.setTooltipText(binding.cxSkipResumeCall, getString(R.string.jlmod_tooltip_skip_resume_call));
		initSoundBankSpinner();
		initSkinSpinner();
		if (ekaEmbeddedConfig) {
			addEkaPhoneSettings();
			addEkaFilterSettings();
		}
		if (!isProfile) {
			textureGameDir = new File(path);
			addTextureSettings(textureGameDir.getName());
		}
	}

	/**
	 * EKA2L1 owns orientation when JL-Mod is embedded. Keep this reflective so
	 * the JL-Mod library can still run without EKA2L1 on the classpath.
	 */
	private void applyHostOrientation() {
		try {
			Class<?> modelClass = Class.forName("com.github.eka2l1.phone.PhoneModel");
			modelClass.getMethod("applyOrientation", android.app.Activity.class).invoke(null, this);
		} catch (ReflectiveOperationException | LinkageError e) {
			// Standalone JL-Mod has no EKA2L1 phone orientation policy.
		}
	}

	private View wrapHostContent(View content) {
		try {
			Class<?> phoneUi = Class.forName("com.github.eka2l1.phone.PhoneUi");
			return (View) phoneUi.getMethod("wrap", android.app.Activity.class, View.class, boolean.class)
					.invoke(null, this, content, true);
		} catch (ReflectiveOperationException | LinkageError e) {
			Log.w(TAG, "EKA2L1 handset frame is unavailable", e);
			return content;
		}
	}

	private void simplifyEmbeddedSettings() {
		binding.rootConfigFont.setVisibility(View.GONE);
		binding.rootConfigInput.setVisibility(View.GONE);
		binding.rootConfigEmulation.setVisibility(View.GONE);
		binding.rootConfigAudio.setVisibility(View.GONE);
		binding.rootConfigSystem.setVisibility(View.GONE);

		java.util.Set<Integer> keep = new java.util.HashSet<>(java.util.Arrays.asList(
				R.id.tvConfigScreenTitle, R.id.cmdScreenSizePresets, R.id.tfScreenWidth,
				R.id.cmdSwapSizes, R.id.tfScreenHeight, R.id.cmdAddToPreset, R.id.cbLockAspect));
		android.view.ViewGroup screen = binding.rootConfigScreen;
		for (int i = 0; i < screen.getChildCount(); i++) {
			View child = screen.getChildAt(i);
			if (!keep.contains(child.getId())) child.setVisibility(View.GONE);
		}
	}

	private void addTextureSettings(String appId) {
		textureOptions = TextureOptions.load(new File(workDir), appId);
		LinearLayout page = (LinearLayout) binding.getRoot().getChildAt(0);
		LinearLayout card = new LinearLayout(this);
		card.setOrientation(LinearLayout.VERTICAL);
		int padding = dp(12);
		card.setPadding(padding, padding, padding, padding);
		LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
		layout.setMargins(dp(5), dp(5), dp(5), dp(5));
		card.setLayoutParams(layout);
		android.util.TypedValue background = new android.util.TypedValue();
		if (getTheme().resolveAttribute(R.attr.jlmod_bg_config_card, background, true)) {
			card.setBackgroundResource(background.resourceId);
		}
		TextView title = new TextView(this);
		title.setText("纹理包（仅当前 Java 游戏）");
		title.setTextSize(18);
		card.addView(title);
		textureDumpSwitch = new Switch(this);
		textureDumpSwitch.setId(R.id.texture_dump_enabled);
		textureDumpSwitch.setText("导出游戏内部贴图（PNG）");
		textureDumpSwitch.setChecked(textureOptions.isDumpEnabled());
		textureSettingsInitialized = true;
		card.addView(textureDumpSwitch);
		textureDumpSwitch.setOnCheckedChangeListener((button, checked) -> {
			if (!textureSettingsInitialized) return;
			if (checked) startConfiguredTextureScan();
			else if (textureScan != null && !textureScan.isDone()) cancelConfiguredTextureScan();
		});
		textureScanButton = new android.widget.Button(this);
		textureScanButton.setText("立即扫描并提取资源");
		textureScanButton.setOnClickListener(v -> {
			if (textureScan != null && !textureScan.isDone()) cancelConfiguredTextureScan();
			else startConfiguredTextureScan();
		});
		card.addView(textureScanButton);
		textureScanStatus = new TextView(this);
		textureScanStatus.setText("静态扫描默认不运行；可在游戏启动前提取 res.jar 或 res/ 中的图片。");
		card.addView(textureScanStatus);
		textureReplaceSwitch = new Switch(this);
		textureReplaceSwitch.setId(R.id.texture_replace_enabled);
		textureReplaceSwitch.setText("加载高清纹理包");
		textureReplaceSwitch.setChecked(textureOptions.isReplaceEnabled());
		card.addView(textureReplaceSwitch);
		TextView paths = new TextView(this);
		paths.setText("导出目录：\n" + textureOptions.getDumpPath()
				+ "\n\n替换目录：\n" + textureOptions.getReplacementPath()
				+ "\n\n替换图片须保留导出文件名。保存后完全退出并重启游戏。");
		paths.setTextIsSelectable(true);
		card.addView(paths);
		page.addView(card, ekaEmbeddedConfig ? 1 : 0);
	}

	private void startConfiguredTextureScan() {
		if (textureScan != null && !textureScan.isDone()) return;
		try {
			textureScan = javax.microedition.lcdui.TextureResources.startPreExtraction(
					new File(workDir), textureGameDir.getName(), textureGameDir);
			textureScanButton.setText("取消扫描");
			textureScanStatus.setText("正在扫描游戏静态资源…");
			updateConfiguredTextureScan();
		} catch (IOException e) {
			textureScanStatus.setText("无法开始扫描：" + e.getMessage());
			android.widget.Toast.makeText(this, "无法开始纹理扫描：" + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
		}
	}

	private void cancelConfiguredTextureScan() {
		if (textureScan == null || textureScan.isDone()) return;
		textureScan.cancel();
		textureScanButton.setEnabled(false);
		textureScanStatus.setText("正在取消扫描…");
	}

	private void updateConfiguredTextureScan() {
		javax.microedition.lcdui.TextureResources.ScanHandle scan = textureScan;
		if (scan == null || isFinishing()) return;
		if (scan.isDone()) {
			textureScanButton.setEnabled(true);
			textureScanButton.setText("重新扫描资源");
			String status = scan.getStatus();
			String label;
			if (scan.isCancelled() || "cancelled".equals(status)) label = "已取消";
			else if ("limited".equals(status)) label = "已达扫描上限";
			else if ("failed".equals(status)) label = "扫描失败";
			else if ("partial".equals(status)) label = "扫描部分完成";
			else label = "扫描完成";
			textureScanStatus.setText(label
					+ "：检查 " + scan.getEntries() + " 项，识别图片 " + scan.getImages()
					+ " 张，写出 " + scan.getExported() + " 张，跳过 " + scan.getSkipped()
					+ " 项（" + scan.getBytes() + " bytes）");
			return;
		}
		textureScanStatus.setText("扫描中：检查 " + scan.getEntries() + " 项，识别 "
				+ scan.getImages() + " 张，写出 " + scan.getExported() + " 张（"
				+ scan.getBytes() + " bytes）");
		textureScanHandler.postDelayed(this::updateConfiguredTextureScan, 400);
	}

	private void saveTextureOptions() throws IOException {
		if (textureOptions != null && textureDumpSwitch != null && textureReplaceSwitch != null
				&& (textureOptions.isDumpEnabled() != textureDumpSwitch.isChecked()
				|| textureOptions.isReplaceEnabled() != textureReplaceSwitch.isChecked())) {
			textureOptions = textureOptions.save(textureDumpSwitch.isChecked(), textureReplaceSwitch.isChecked());
		}
	}

	private void addEkaFilterSettings() {
		LinearLayout page = (LinearLayout) binding.getRoot().getChildAt(0);
		LinearLayout card = new LinearLayout(this);
		card.setOrientation(LinearLayout.VERTICAL);
		int padding = dp(12);
		card.setPadding(padding, padding, padding, padding);
		LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
				LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
		cardParams.setMargins(dp(5), dp(5), dp(5), dp(5));
		card.setLayoutParams(cardParams);
		android.util.TypedValue background = new android.util.TypedValue();
		if (getTheme().resolveAttribute(R.attr.jlmod_bg_config_card, background, true)) {
			card.setBackgroundResource(background.resourceId);
		}

		TextView title = new TextView(this);
		title.setText(R.string.jlmod_eka_filter_title);
		title.setTextSize(18);
		title.setGravity(android.view.Gravity.CENTER);
		card.addView(title, new LinearLayout.LayoutParams(
				LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));

		ekaFilterSwitch = new Switch(this);
		ekaFilterSwitch.setText(R.string.jlmod_eka_filter_enabled);
		ekaFilterSwitch.setChecked(EkaFilterBridge.isEnabled());
		card.addView(ekaFilterSwitch);

		TextView shaderTitle = new TextView(this);
		shaderTitle.setText(R.string.jlmod_eka_filter_shader);
		card.addView(shaderTitle);
		ekaFilterSpinner = new Spinner(this);
		ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
				android.R.layout.simple_spinner_item, EkaFilterBridge.getShaderNames());
		adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		ekaFilterSpinner.setAdapter(adapter);
		card.addView(ekaFilterSpinner);
		String selected = EkaFilterBridge.getShaderName();
		int selectedIndex = adapter.getPosition(selected);
		ekaFilterSpinner.setSelection(Math.max(0, selectedIndex));
		shaderTitle.setVisibility(ekaFilterSwitch.isChecked() ? View.VISIBLE : View.GONE);
		ekaFilterSpinner.setVisibility(ekaFilterSwitch.isChecked() ? View.VISIBLE : View.GONE);
		ekaFilterSwitch.setOnCheckedChangeListener((button, checked) -> {
			shaderTitle.setVisibility(checked ? View.VISIBLE : View.GONE);
			ekaFilterSpinner.setVisibility(checked ? View.VISIBLE : View.GONE);
		});
		page.addView(card);
	}

	private void addEkaPhoneSettings() {
		LinearLayout page = (LinearLayout) binding.getRoot().getChildAt(0);
		LinearLayout card = new LinearLayout(this);
		card.setOrientation(LinearLayout.VERTICAL);
		int padding = dp(12);
		card.setPadding(padding, padding, padding, padding);
		LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
				LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
		cardParams.setMargins(dp(5), dp(5), dp(5), dp(5));
		card.setLayoutParams(cardParams);
		android.util.TypedValue background = new android.util.TypedValue();
		if (getTheme().resolveAttribute(R.attr.jlmod_bg_config_card, background, true)) {
			card.setBackgroundResource(background.resourceId);
		}
		TextView title = new TextView(this);
		title.setText("机型与屏幕方向");
		title.setTextSize(18);
		title.setGravity(android.view.Gravity.CENTER);
		card.addView(title, new LinearLayout.LayoutParams(-1, dp(42)));

		TextView modelTitle = new TextView(this);
		modelTitle.setText("机型");
		card.addView(modelTitle);
		Spinner modelSpinner = new Spinner(this);
		String[] modelNames = {"ULTRA", "N5320", "N73", "N86", "N8", "QD"};
		String[] modelLabels = {"N-Gage Ultra", "Nokia 5320 XpressMusic", "Nokia N73", "Nokia N86", "Nokia N8", "N-Gage QD"};
		ArrayAdapter<String> modelAdapter = new ArrayAdapter<>(this,
				android.R.layout.simple_spinner_item, modelLabels);
		modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		modelSpinner.setAdapter(modelAdapter);
		int modelIndex = java.util.Arrays.asList(modelNames).indexOf(getEkaPhoneValue("getPhoneModelName", "N73"));
		final int initialModelIndex = modelIndex >= 0 ? modelIndex : java.util.Arrays.asList(modelNames).indexOf("N73");
		modelSpinner.setSelection(initialModelIndex);
		modelSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
			private int lastPosition = initialModelIndex;
			@Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
				// Binding and stale selection callbacks must never change the ROM/model.
				if (position < 0 || position >= modelNames.length
						|| position != parent.getSelectedItemPosition() || position == lastPosition) return;
				lastPosition = position;
				if (!modelNames[position].equals(getEkaPhoneValue("getPhoneModelName", modelNames[position]))) {
					callEkaPhoneSetter("setPhoneModelFromSettings", modelNames[position]);
				}
			}
			@Override public void onNothingSelected(AdapterView<?> parent) {}
		});
		card.addView(modelSpinner);

		TextView orientationTitle = new TextView(this);
		orientationTitle.setText("屏幕方向");
		card.addView(orientationTitle);
		Spinner orientationSpinner = new Spinner(this);
		String[] modes = {"auto", "portrait", "landscape"};
		String[] modeLabels = {"机型默认", "竖屏", "横屏"};
		ArrayAdapter<String> modeAdapter = new ArrayAdapter<>(this,
				android.R.layout.simple_spinner_item, modeLabels);
		modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		orientationSpinner.setAdapter(modeAdapter);
		final int initialOrientationIndex = Math.max(0, java.util.Arrays.asList(modes)
				.indexOf(getEkaPhoneValue("getPhoneOrientation", "auto")));
		orientationSpinner.setSelection(initialOrientationIndex);
		orientationSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
			private int lastPosition = initialOrientationIndex;
			@Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
				if (position < 0 || position >= modes.length
						|| position != parent.getSelectedItemPosition() || position == lastPosition) return;
				lastPosition = position;
				if (!modes[position].equals(getEkaPhoneValue("getPhoneOrientation", modes[position]))) {
					callEkaPhoneSetter("setPhoneOrientationFromSettings", modes[position]);
				}
			}
			@Override public void onNothingSelected(AdapterView<?> parent) {}
		});
		card.addView(orientationSpinner);
		page.addView(card, 0);
	}

	private String getEkaPhoneValue(String method, String fallback) {
		try {
			Class<?> phoneUi = Class.forName("com.github.eka2l1.phone.PhoneUi");
			return (String) phoneUi.getMethod(method).invoke(null);
		} catch (ReflectiveOperationException | LinkageError e) {
			return fallback;
		}
	}

	private void callEkaPhoneSetter(String method, String value) {
		try {
			Class<?> phoneUi = Class.forName("com.github.eka2l1.phone.PhoneUi");
			phoneUi.getMethod(method, android.app.Activity.class, String.class).invoke(null, this, value);
		} catch (ReflectiveOperationException | LinkageError e) {
			Log.w(TAG, "Unable to update EKA2L1 handset settings", e);
		}
	}

	private int dp(int value) {
		return Math.round(value * getResources().getDisplayMetrics().density);
	}

	private void saveEmbeddedSettings() {
		saveParams();
		String shaderName = ekaFilterSpinner == null || ekaFilterSpinner.getSelectedItem() == null
				? "Default" : ekaFilterSpinner.getSelectedItem().toString();
		EkaFilterBridge.save(ekaFilterSwitch != null && ekaFilterSwitch.isChecked(), shaderName);
		finish();
	}

	private boolean isEmbeddedInEka2l1() {
		try {
			Class.forName("com.github.eka2l1.phone.PhoneModel");
			return true;
		} catch (ClassNotFoundException | LinkageError e) {
			return false;
		}
	}

	private void initSkinSpinner() {
		File dir = new File(workDir + Config.SKINS_DIR);
		if (!dir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
		}
		ArrayAdapter<String> skinAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item);
		skinAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		binding.spSkin.setAdapter(skinAdapter);
		skinAdapter.add(getString(R.string.jlmod_pref_skin_not_set));
		String[] files = dir.list((d, n) -> new File(d, n).isFile());
		if (files != null) {
			Arrays.sort(files, (o1, o2) -> {
				int res = o1.compareToIgnoreCase(o2);
				return res != 0 ? res : o1.compareTo(o2);
			});
			skinAdapter.addAll(files);
		}
		skinAdapter.notifyDataSetChanged();
	}

	private void initSoundBankSpinner() {
		File dir = new File(workDir + Config.SOUNDBANKS_DIR);
		if (!dir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
		}
		ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item);
		adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		binding.spSoundBank.setAdapter(adapter);
		adapter.add(getString(R.string.jlmod_default_label, "Android"));
		String[] files = dir.list((d, n) -> new File(d, n).isFile());
		if (files != null) {
			Arrays.sort(files, (o1, o2) -> {
				int res = o1.compareToIgnoreCase(o2);
				return res != 0 ? res : o1.compareTo(o2);
			});
			adapter.addAll(files);
		}
		adapter.notifyDataSetChanged();
	}

	private void setSpinnerSelection(Spinner spinner, String item) {
		//noinspection unchecked
		ArrayAdapter<String> adapter = (ArrayAdapter<String>) spinner.getAdapter();
		spinner.setSelection(Math.max(adapter.getPosition(item), 0));
	}

	private void onLockAspectChanged(CompoundButton cb, boolean isChecked) {
		if (isChecked) {
			float w;
			try {
				w = Integer.parseInt(binding.tfScreenWidth.getText().toString());
			} catch (Exception ignored) {
				w = 0;
			}
			if (w <= 0) {
				cb.setChecked(false);
				return;
			}
			float h;
			try {
				h = Integer.parseInt(binding.tfScreenHeight.getText().toString());
			} catch (Exception ignored) {
				h = 0;
			}
			if (h <= 0) {
				cb.setChecked(false);
				return;
			}
			float finalW = w;
			float finalH = h;
			binding.tfScreenWidth.setOnFocusChangeListener(new ResolutionAutoFill(binding.tfScreenWidth, binding.tfScreenHeight, finalH / finalW));
			binding.tfScreenHeight.setOnFocusChangeListener(new ResolutionAutoFill(binding.tfScreenHeight, binding.tfScreenWidth, finalW / finalH));

		} else {
			View.OnFocusChangeListener listener = binding.tfScreenWidth.getOnFocusChangeListener();
			if (listener != null) {
				listener.onFocusChange(binding.tfScreenWidth, false);
				binding.tfScreenWidth.setOnFocusChangeListener(null);
			}
			listener = binding.tfScreenHeight.getOnFocusChangeListener();
			if (listener != null) {
				listener.onFocusChange(binding.tfScreenHeight, false);
				binding.tfScreenHeight.setOnFocusChangeListener(null);
			}
		}
	}

	void loadConfig() {
		params = ProfilesManager.loadConfig(configDir);
		if (params == null && defProfile != null) {
			FileUtils.copyFiles(new File(Config.getProfilesDir(), defProfile), configDir, null);
			params = ProfilesManager.loadConfig(configDir);
		}
		if (params == null) {
			params = new ProfileModel(configDir);
		}
	}

	private void showShaderSettings(View v) {
		ShaderInfo shader = (ShaderInfo) binding.spShader.getSelectedItem();
		params.shader = shader;
		ShaderTuneAlert.newInstance(shader).show(getSupportFragmentManager(), "ShaderTuning");
	}

	private void initShaderSpinner() {
		if (shaders != null) {
			return;
		}
		File dir = new File(workDir + Config.SHADERS_DIR);
		if (!dir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
		}
		shaders = new ArrayList<>();
		ArrayAdapter<ShaderInfo> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, shaders);
		adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		binding.spShader.setAdapter(adapter);
		String[] files = dir.list();
		if (files != null) {
			for (String fileName : files) {
				if (!TextUtils.endsWithIgnoreCase(fileName, ".ini")) {
					continue;
				}
				File file = new File(dir, fileName);
				String text;
				try {
					//noinspection CharsetObjectCanBeUsed
					text = FilesKt.readText(file, Charset.forName("UTF-8"));
				} catch (Exception e) {
					Log.e(TAG, "getText: " + file, e);
					continue;
				}

				String[] split = text.split("[\\n\\r]+");
				ShaderInfo info = null;
				for (String line : split) {
					if (line.startsWith("[")) {
						if (info != null && info.fragment != null && info.vertex != null) {
							shaders.add(info);
						}
						info = new ShaderInfo(line.replaceAll("[\\[\\]]", ""), "unknown");
					} else if (info != null) {
						try {
							info.set(line);
						} catch (Exception e) {
							Log.e(TAG, "initShaderSpinner: ", e);
						}
					}
				}
				if (info != null && info.fragment != null && info.vertex != null) {
					shaders.add(info);
				}
			}
			Collections.sort(shaders);
		}
		shaders.add(0, new ShaderInfo(getString(R.string.jlmod_identity_filter), "woesss"));
		adapter.notifyDataSetChanged();
		ShaderInfo selected = params.shader;
		if (selected != null) {
			int position = shaders.indexOf(selected);
			if (position > 0) {
				shaders.get(position).values = selected.values;
				binding.spShader.setSelection(position);
			}
		}
	}

	private void showCharsetPicker(View v) {
		String[] charsets = Charset.availableCharsets().keySet().toArray(new String[0]);
		new AlertDialog.Builder(this).setItems(charsets, (d, w) -> {
			String text = binding.tfSystemProperties.getText().toString();
			String key = "microedition.encoding:";
			int idx = text.lastIndexOf(key);
			if (idx != -1) {
				int nl = text.indexOf('\n', idx);
				text = text.substring(0, idx + key.length()) + " " + charsets[w] + (nl == -1 ? "\n" : text.substring(nl));
				binding.tfSystemProperties.setText(text);
				return;
			}

			if (!text.endsWith("\n")) {
				binding.tfSystemProperties.append("\n");
			}
			binding.tfSystemProperties.append(key);
			binding.tfSystemProperties.append(" ");
			binding.tfSystemProperties.append(charsets[w]);
			binding.tfSystemProperties.append("\n");
		}).setTitle(R.string.jlmod_pref_encoding_title).show();
	}

	private void loadKeyLayout() {
		File file = new File(configDir, Config.MIDLET_KEY_LAYOUT_FILE);
		keylayoutFile = file;
		if (isProfile || file.exists()) {
			return;
		}
		if (defProfile == null) {
			return;
		}
		File defaultKeyLayoutFile = new File(Config.getProfilesDir() + defProfile, Config.MIDLET_KEY_LAYOUT_FILE);
		if (!defaultKeyLayoutFile.exists()) {
			return;
		}
		try {
			FileUtils.copyFileUsingChannel(defaultKeyLayoutFile, file);
		} catch (IOException e) {
			e.printStackTrace();
		}
	}

	@Override
	protected void onDestroy() {
		textureScanHandler.removeCallbacksAndMessages(null);
		if (textureScan != null && !textureScan.isDone()) textureScan.cancel();
		super.onDestroy();
	}

	@Override
	public void onPause() {
		if (needShow && configDir != null) {
			saveParams();
		}
		super.onPause();
	}

	@Override
	protected void onResume() {
		super.onResume();
		applyHostOrientation();
		if (needShow) {
			loadParams(true);
		}
	}

	@Override
	public void onConfigurationChanged(@NonNull Configuration newConfig) {
		super.onConfigurationChanged(newConfig);
		fillScreenSizePresets(display.getWidth(), display.getHeight());
	}

	private void fillScreenSizePresets(int w, int h) {
		ArrayList<Size> screenPresets = this.screenPresets;
		screenPresets.clear();

		screenPresets.add(new Size(128, 128));
		screenPresets.add(new Size(128, 160));
		screenPresets.add(new Size(132, 176));
		screenPresets.add(new Size(176, 220));
		screenPresets.add(new Size(240, 320));
		screenPresets.add(new Size(352, 416));
		screenPresets.add(new Size(640, 360));
		screenPresets.add(new Size(800, 480));

		if (w > h) {
			screenPresets.add(new Size(h * 3 / 4, h));
			screenPresets.add(new Size(h * 4 / 3, h));
		} else {
			screenPresets.add(new Size(w, w * 4 / 3));
			screenPresets.add(new Size(w, w * 3 / 4));
		}

		screenPresets.add(new Size(w, h));
		Set<String> preset = PreferenceManager.getDefaultSharedPreferences(this)
				.getStringSet("ResolutionsPreset", null);
		if (preset != null) {
			for (String s : preset) {
				Size size = Size.parse(s);
				if (size != null) {
					screenPresets.add(size);
				}
			}
		}
		Collections.sort(screenPresets);
		Size prev = null;
		for (Iterator<Size> iterator = screenPresets.iterator(); iterator.hasNext(); ) {
			Size next = iterator.next();
			if (next.equals(prev)) iterator.remove();
			else prev = next;
		}
	}

	private void addFontSizePreset(String title, int small, int medium, int large) {
		fontPresetValues.add(new int[]{small, medium, large});
		fontPresetTitles.add(title);
	}

	@SuppressLint("SetTextI18n")
	public void loadParams(boolean reloadFromFile) {
		if (reloadFromFile) {
			loadConfig();
		}
		int screenWidth = params.screenWidth;
		if (screenWidth != 0) {
			binding.tfScreenWidth.setText(Integer.toString(screenWidth));
		}
		int screenHeight = params.screenHeight;
		if (screenHeight != 0) {
			binding.tfScreenHeight.setText(Integer.toString(screenHeight));
		}
		binding.tfScreenBack.setText(String.format("%06X", params.screenBackgroundColor));
		setSpinnerSelection(binding.spSkin, params.screenBackgroundImage);
		binding.tfScaleRatioValue.setText(Integer.toString(params.screenScaleRatio));
		binding.spOrientation.setSelection(params.orientation);
		binding.spScaleType.setSelection(params.screenScaleType);
		binding.spScreenGravity.setSelection(params.screenGravity);
		binding.etScreenPadding.setText(Integer.toString(params.screenPadding));
		binding.cxFilter.setChecked(params.screenFilter);
		binding.cxImmediate.setChecked(params.immediateMode);
		binding.cxParallel.setChecked(params.parallelRedrawScreen);
		binding.cxForceFullscreen.setChecked(params.forceFullscreen);
		binding.spGraphicsMode.setSelection(params.graphicsMode);
		if (shaders != null) {
			int position = shaders.indexOf(params.shader);
			if (position > 0) {
				shaders.get(position).values =  params.shader.values;
				binding.spShader.setSelection(position);
			} else {
				binding.spShader.setSelection(0);
			}
		}
		binding.cxShowFps.setChecked(params.showFps);

		binding.tfFontSizeSmall.setText(Integer.toString(params.fontSizeSmall));
		binding.tfFontSizeMedium.setText(Integer.toString(params.fontSizeMedium));
		binding.tfFontSizeLarge.setText(Integer.toString(params.fontSizeLarge));
		binding.cxFontSizeInSP.setChecked(params.fontApplyDimensions);
		binding.cxFontAA.setChecked(params.fontAA);
		boolean showVk = params.showKeyboard;
		binding.cxIsShowKeyboard.setChecked(showVk);
		binding.groupVkConfig.setVisibility(showVk ? View.VISIBLE : View.GONE);
		binding.cxVKFeedback.setChecked(params.vkFeedback);
		binding.cxVKForceOpacity.setChecked(params.vkForceOpacity);
		binding.cxTouchInput.setChecked(params.touchInput);
		int fpsLimit = params.fpsLimit;
		binding.etFpsLimit.setText(fpsLimit > 0 ? Integer.toString(fpsLimit) : "");

		binding.spLayout.setSelection(params.keyCodesLayout);
		binding.spButtonsShape.setSelection(params.vkButtonShape);
		binding.sbVKAlpha.setProgress(params.vkAlpha);
		int vkHideDelay = params.vkHideDelay;
		binding.tfVKHideDelay.setText(vkHideDelay > 0 ? Integer.toString(vkHideDelay) : "");

		binding.tfVKBack.setText(String.format("%06X", params.vkBgColor));
		binding.tfVKFore.setText(String.format("%06X", params.vkFgColor));
		binding.tfVKSelBack.setText(String.format("%06X", params.vkBgColorSelected));
		binding.tfVKSelFore.setText(String.format("%06X", params.vkFgColorSelected));
		binding.tfVKOutline.setText(String.format("%06X", params.vkOutlineColor));

		binding.cxSkipResumeCall.setChecked(params.skipResumeCall);
		setSpinnerSelection(binding.spSoundBank, params.soundBank);

		String systemProperties = params.systemProperties;
		if (systemProperties == null) {
			systemProperties = ContextHolder.getAssetAsString("defaults/system.props");
		}
		binding.tfSystemProperties.setText(getSystemProperties(systemProperties));
	}

	private void saveParams() {
		try {
			int width;
			try {
				width = Integer.parseInt(binding.tfScreenWidth.getText().toString());
			} catch (NumberFormatException e) {
				width = 0;
			}
			params.screenWidth = width;
			int height;
			try {
				height = Integer.parseInt(binding.tfScreenHeight.getText().toString());
			} catch (NumberFormatException e) {
				height = 0;
			}
			params.screenHeight = height;
			try {
				params.screenBackgroundColor = Integer.parseInt(binding.tfScreenBack.getText().toString(), 16);
			} catch (NumberFormatException ignored) {
			}
			params.screenBackgroundImage = binding.spSkin.getSelectedItemPosition() > 0 ? (String) binding.spSkin.getSelectedItem() : null;
			try {
				params.screenScaleRatio = Integer.parseInt(binding.tfScaleRatioValue.getText().toString());
			} catch (NumberFormatException e) {
				params.screenScaleRatio = 100;
			}
			params.orientation = binding.spOrientation.getSelectedItemPosition();
			params.screenGravity = binding.spScreenGravity.getSelectedItemPosition();
			try {
				params.screenPadding = Integer.parseInt(binding.etScreenPadding.getText().toString());
			} catch (NumberFormatException e) {
				params.screenPadding = 0;
			}
			params.screenScaleType = binding.spScaleType.getSelectedItemPosition();
			params.screenFilter = binding.cxFilter.isChecked();
			params.immediateMode = binding.cxImmediate.isChecked();
			int mode = binding.spGraphicsMode.getSelectedItemPosition();
			params.graphicsMode = mode;
			if (mode == 1) {
				if (binding.spShader.getSelectedItemPosition() == 0)
					params.shader = null;
				else
					params.shader = (ShaderInfo) binding.spShader.getSelectedItem();
			}
			params.parallelRedrawScreen = binding.cxParallel.isChecked();
			params.forceFullscreen = binding.cxForceFullscreen.isChecked();
			params.showFps = binding.cxShowFps.isChecked();
			try {
				params.fpsLimit = Integer.parseInt(binding.etFpsLimit.getText().toString());
			} catch (NumberFormatException e) {
				params.fpsLimit = 0;
			}

			try {
				params.fontSizeSmall = Integer.parseInt(binding.tfFontSizeSmall.getText().toString());
			} catch (NumberFormatException e) {
				params.fontSizeSmall = 0;
			}
			try {
				params.fontSizeMedium = Integer.parseInt(binding.tfFontSizeMedium.getText().toString());
			} catch (NumberFormatException e) {
				params.fontSizeMedium = 0;
			}
			try {
				params.fontSizeLarge = Integer.parseInt(binding.tfFontSizeLarge.getText().toString());
			} catch (NumberFormatException e) {
				params.fontSizeLarge = 0;
			}
			params.fontApplyDimensions = binding.cxFontSizeInSP.isChecked();
			params.fontAA = binding.cxFontAA.isChecked();
			params.showKeyboard = binding.cxIsShowKeyboard.isChecked();
			params.vkFeedback = binding.cxVKFeedback.isChecked();
			params.vkForceOpacity = binding.cxVKForceOpacity.isChecked();
			params.touchInput = binding.cxTouchInput.isChecked();

			params.keyCodesLayout = binding.spLayout.getSelectedItemPosition();
			params.vkButtonShape = binding.spButtonsShape.getSelectedItemPosition();
			params.vkAlpha = binding.sbVKAlpha.getProgress();
			try {
				params.vkHideDelay = Integer.parseInt(binding.tfVKHideDelay.getText().toString());
			} catch (NumberFormatException e) {
				params.vkHideDelay = 0;
			}
			try {
				params.vkBgColor = Integer.parseInt(binding.tfVKBack.getText().toString(), 16);
			} catch (Exception ignored) {
			}
			try {
				params.vkFgColor = Integer.parseInt(binding.tfVKFore.getText().toString(), 16);
			} catch (Exception ignored) {
			}
			try {
				params.vkBgColorSelected = Integer.parseInt(binding.tfVKSelBack.getText().toString(), 16);
			} catch (Exception ignored) {
			}
			try {
				params.vkFgColorSelected = Integer.parseInt(binding.tfVKSelFore.getText().toString(), 16);
			} catch (Exception ignored) {
			}
			try {
				params.vkOutlineColor = Integer.parseInt(binding.tfVKOutline.getText().toString(), 16);
			} catch (Exception ignored) {
			}
			params.skipResumeCall = binding.cxSkipResumeCall.isChecked();
			params.soundBank = binding.spSoundBank.getSelectedItemPosition() > 0 ? (String) binding.spSoundBank.getSelectedItem() : null;
			params.systemProperties = getSystemProperties(binding.tfSystemProperties.getText().toString());

			saveTextureOptions();
			ProfilesManager.saveConfig(params);
		} catch (Throwable t) {
			t.printStackTrace();
			Toast.makeText(this, "Java 设置保存失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
		}
	}

	@NonNull
	private String getSystemProperties(String text) {
		String[] lines = text.split("[\\r\\n]+");
		ArrayList<String> list = new ArrayList<>();
		Set<String> keys = new HashSet<>();
		for (int i = lines.length - 1; i >= 0; i--) {
			String line = lines[i];
			int colon = line.indexOf(':');
			if (colon != -1 && keys.add(line.substring(0, colon).trim())) {
				list.add(line);
			}
		}
		Collections.sort(list);
		StringBuilder sb = new StringBuilder();
		for (String string : list) {
			sb.append(string);
			sb.append("\n");
		}
		return sb.toString();
	}

	@Override
	public boolean onCreateOptionsMenu(Menu menu) {
		MenuInflater inflater = getMenuInflater();
		inflater.inflate(R.menu.jlmod_config, menu);
		if (isProfile) {
			menu.findItem(R.id.action_start).setVisible(false);
			menu.findItem(R.id.action_clear_data).setVisible(false);
		}
		if (ekaEmbeddedConfig) {
			menu.findItem(R.id.action_start).setVisible(false);
			menu.findItem(R.id.action_save_java_settings).setVisible(true);
			menu.findItem(R.id.action_clear_data).setVisible(false);
			menu.findItem(R.id.action_reset_settings).setVisible(false);
			menu.findItem(R.id.action_reset_layout).setVisible(false);
			menu.findItem(R.id.action_load_profile).setVisible(false);
			menu.findItem(R.id.action_save_profile).setVisible(false);
		}
		return true;
	}

	@Override
	public boolean onOptionsItemSelected(MenuItem item) {
		int itemId = item.getItemId();
		if (itemId == R.id.action_save_java_settings) {
			saveEmbeddedSettings();
		} else if (itemId == R.id.action_start) {
			startMIDlet();
		} else if (itemId == R.id.action_clear_data) {
			showClearDataDialog();
		} else if (itemId == R.id.action_reset_settings) {
			params = new ProfileModel(configDir);
			loadParams(false);
		} else if (itemId == R.id.action_reset_layout) {
			//noinspection ResultOfMethodCallIgnored
			keylayoutFile.delete();
			loadKeyLayout();
		} else if (itemId == R.id.action_load_profile) {
			LoadProfileAlert.newInstance(keylayoutFile.getParent())
					.show(getSupportFragmentManager(), "load_profile");
		} else if (itemId == R.id.action_save_profile) {
			saveParams();
			SaveProfileAlert.getInstance(keylayoutFile.getParent())
					.show(getSupportFragmentManager(), "save_profile");
		} else if (itemId == android.R.id.home) {
			finish();
		} else {
			return false;
		}
		return true;
	}

	private void showClearDataDialog() {
		AlertDialog.Builder builder = new AlertDialog.Builder(this)
				.setTitle(android.R.string.dialog_alert_title)
				.setMessage(R.string.jlmod_message_clear_data)
				.setPositiveButton(android.R.string.ok, (d, w) -> FileUtils.clearDirectory(dataDir))
				.setNegativeButton(android.R.string.cancel, null);
		builder.show();
	}

	private void startMIDlet() {
		if (needShow && configDir != null) {
			saveParams();
		}
		Intent i = new Intent(this, MicroActivity.class);
		i.setData(getIntent().getData());
		i.putExtra(KEY_MIDLET_NAME, getIntent().getStringExtra(KEY_MIDLET_NAME));
		startActivity(i);
		finish();
	}

	@SuppressLint("SetTextI18n")
	@Override
	public void onClick(View v) {
		int id = v.getId();
		if (id == R.id.cmdSwapSizes) {
			String tmp = binding.tfScreenWidth.getText().toString();
			binding.tfScreenWidth.setText(binding.tfScreenHeight.getText().toString());
			binding.tfScreenHeight.setText(tmp);
		} else if (id == R.id.cmdFontSizePresets) {
			new AlertDialog.Builder(this)
					.setTitle(getString(R.string.jlmod_SIZE_PRESETS))
					.setItems(fontPresetTitles.toArray(new String[0]),
							(dialog, which) -> {
								int[] values = fontPresetValues.get(which);
								binding.tfFontSizeSmall.setText(Integer.toString(values[0]));
								binding.tfFontSizeMedium.setText(Integer.toString(values[1]));
								binding.tfFontSizeLarge.setText(Integer.toString(values[2]));
							})
					.show();
		} else if (id == R.id.cmdScreenBack) {
			showColorPicker(binding.tfScreenBack);
		} else if (id == R.id.cmdVKBack) {
			showColorPicker(binding.tfVKBack);
		} else if (id == R.id.cmdVKFore) {
			showColorPicker(binding.tfVKFore);
		} else if (id == R.id.cmdVKSelFore) {
			showColorPicker(binding.tfVKSelFore);
		} else if (id == R.id.cmdVKSelBack) {
			showColorPicker(binding.tfVKSelBack);
		} else if (id == R.id.cmdVKOutline) {
			showColorPicker(binding.tfVKOutline);
		} else if (id == R.id.cmdKeyMappings) {
			Intent i = new Intent(getIntent().getAction(), Uri.parse(configDir.getPath()),
					this, KeyMapperActivity.class);
			startActivity(i);
		}
	}

	@SuppressLint("SetTextI18n")
	private void showScreenPresets(View v) {
		ListPopupWindow popup = new ListPopupWindow(this);
		popup.setAnchorView(v);
		popup.setModal(true);
		ArrayAdapter<Size> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, screenPresets);
		popup.setAdapter(adapter);
		final Resources res = getResources();
		int maxWidth = res.getDisplayMetrics().widthPixels;
		popup.setWidth(ViewUtils.measureListViewWidth(adapter, null, this, maxWidth));
		popup.setOnItemClickListener((parent, view, position, id) -> {
			Size size = ((Size) parent.getItemAtPosition(position));
			binding.tfScreenWidth.setText(Integer.toString(size.width));
			binding.tfScreenHeight.setText(Integer.toString(size.height));
			popup.dismiss();
		});
		popup.show();
	}

	private void showColorPicker(EditText et) {
		AmbilWarnaDialog.OnAmbilWarnaListener colorListener = new AmbilWarnaDialog.OnAmbilWarnaListener() {
			@SuppressLint("NewApi")
			@Override
			public void onOk(AmbilWarnaDialog dialog, int color) {
				et.setText(String.format("%06X", color & 0xFFFFFF));
				ColorDrawable drawable = (ColorDrawable) TextViewCompat.getCompoundDrawablesRelative(et)[2];
				drawable.setColor(color);
			}

			@Override
			public void onCancel(AmbilWarnaDialog dialog) {
			}
		};

		int color;
		try {
			color = Integer.parseInt(et.getText().toString().trim(), 16);
		} catch (NumberFormatException ignored) {
			color = 0;
		}
		new AmbilWarnaDialog(this, color | 0xFF000000, colorListener).show();
	}

	private void addResolutionToPresets() {
		int w;
		int h;
		try {
			w = Integer.parseInt(binding.tfScreenWidth.getText().toString());
			h = Integer.parseInt(binding.tfScreenHeight.getText().toString());
		} catch (NumberFormatException e) {
			Toast.makeText(this, R.string.jlmod_invalid_resolution_not_saved, Toast.LENGTH_SHORT).show();
			return;
		}
		if (w <= 0 || h <= 0) {
			Toast.makeText(this, R.string.jlmod_invalid_resolution_not_saved, Toast.LENGTH_SHORT).show();
			return;
		}
		Size size = new Size(w, h);
		int index = Collections.binarySearch(screenPresets, size);
		if (index >= 0) {
			Toast.makeText(this, R.string.jlmod_not_saved_exists, Toast.LENGTH_SHORT).show();
			return;
		}
		screenPresets.add(~index, size);
		SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
		Set<String> set = preferences.getStringSet("ResolutionsPreset", null);
		Set<String> presets = set == null ? new HashSet<>(1) : new HashSet<>(set);
		presets.add(size.toString());
		preferences.edit().putStringSet("ResolutionsPreset", presets).apply();
		Toast.makeText(this, getString(R.string.jlmod_saved, size.toString()), Toast.LENGTH_SHORT).show();
	}

	@Override
	public void onTuneComplete(float[] values) {
		params.shader.values = values;
	}

	private static class ColorTextWatcher implements TextWatcher {
		private final EditText editText;
		private final ColorDrawable drawable;

		@SuppressLint("NewApi")
		ColorTextWatcher(EditText editText) {
			this.editText = editText;
			int size = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 32,
					editText.getResources().getDisplayMetrics());
			ColorDrawable colorDrawable = new ColorDrawable();
			colorDrawable.setBounds(0, 0, size, size);
			TextViewCompat.setCompoundDrawablesRelative(editText, null, null, colorDrawable, null);
			drawable = colorDrawable;
			editText.setFilters(new InputFilter[]{this::filter});
		}

		private CharSequence filter(CharSequence src, int ss, int se, Spanned dst, int ds, int de) {
			StringBuilder sb = new StringBuilder(se - ss);
			boolean changed = false;
			for (int i = ss; i < se; i++) {
				char c = src.charAt(i);
				if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F')) {
					sb.append(c);
				} else if (c >= 'a' && c <= 'f') {
					sb.append((char) (c - 32));
					changed = true;
				} else {
					changed = true;
				}
			}
			if (!changed) {
				return null;
			}
			return sb;
		}

		@Override
		public void beforeTextChanged(CharSequence s, int start, int count, int after) {
		}

		@Override
		public void onTextChanged(CharSequence s, int start, int before, int count) {
			int length = s.length();
			if (length > 6) {
				int st = Math.min(start + count, 6);
				int end = st + (length - 6);
				editText.getText().delete(st, end);
			}
		}

		@Override
		public void afterTextChanged(Editable s) {
			if (s.length() == 0) return;
			try {
				int color = Integer.parseInt(s.toString(), 16);
				drawable.setColor(color | Color.BLACK);
			} catch (NumberFormatException e) {
				drawable.setColor(Color.BLACK);
				s.clear();
			}
		}
	}

	private static class ResolutionAutoFill implements TextWatcher, View.OnFocusChangeListener {
		private final EditText src;
		private final EditText dst;
		private final float aspect;

		public ResolutionAutoFill(EditText src, EditText dst, float aspect) {
			this.src = src;
			this.dst = dst;
			this.aspect = aspect;
			if (src.hasFocus())
				src.addTextChangedListener(this);
		}

		@Override
		public void beforeTextChanged(CharSequence s, int start, int count, int after) {

		}

		@Override
		public void onTextChanged(CharSequence s, int start, int before, int count) {

		}

		@Override
		public void afterTextChanged(Editable s) {
			try {
				int size = Integer.parseInt(src.getText().toString());
				if (size <= 0) return;
				int value = Math.round(size * aspect);
				dst.setText(String.valueOf(value));
			} catch (NumberFormatException ignored) {}
		}

		public void onFocusChange(View v, boolean hasFocus) {
			if (hasFocus) {
				src.addTextChangedListener(this);
			} else {
				src.removeTextChangedListener(this);
			}
		}
	}
}
