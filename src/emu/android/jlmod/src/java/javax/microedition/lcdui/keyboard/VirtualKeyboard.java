/*
 * Copyright 2012 Kulikov Dmitriy
 * Copyright 2017-2021 Nikita Shakarun
 * Copyright 2019-2023 Yury Kharchenko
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
package javax.microedition.lcdui.keyboard;

import static javax.microedition.lcdui.keyboard.KeyMapper.SE_KEY_SPECIAL_GAMING_A;
import static javax.microedition.lcdui.keyboard.KeyMapper.SE_KEY_SPECIAL_GAMING_B;

import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.View;

import androidx.annotation.NonNull;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.graphics.CanvasWrapper;
import javax.microedition.lcdui.overlay.Overlay;
import javax.microedition.shell.MicroActivity;
import javax.microedition.util.ContextHolder;

import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.config.ProfileModel;
import ru.playsoftware.j2meloader.config.ProfilesManager;

public class VirtualKeyboard implements Overlay, Runnable {
	private static final String TAG = VirtualKeyboard.class.getSimpleName();

	private static final String ARROW_LEFT = "←";
	private static final String ARROW_UP = "↑";
	private static final String ARROW_RIGHT = "→";
	private static final String ARROW_DOWN = "↓";
	private static final String ARROW_UP_LEFT = "↖";
	private static final String ARROW_UP_RIGHT = "↗";
	private static final String ARROW_DOWN_LEFT = "↙";
	private static final String ARROW_DOWN_RIGHT = "↘";

	private static final int LAYOUT_SIGNATURE = 0x564B4C00;
	private static final int LAYOUT_VERSION = 3;
	public static final int LAYOUT_EOF = -1;
	public static final int LAYOUT_KEYS = 0;
	public static final int LAYOUT_SCALES = 1;
	@SuppressWarnings("unused")
	public static final int LAYOUT_COLORS = 2;
	public static final int LAYOUT_TYPE = 3;
	private static final int LAYOUT_CONTROL_SETTINGS = 4;
	public static final int LAYOUT_CONTROL_EDITOR = 3;
	public static final int NAVIGATION_DPAD = 0;
	public static final int NAVIGATION_JOYSTICK = 1;
	private static final float JOYSTICK_DEAD_ZONE = 0.18f;
	private static final int NAV_DIRECTION_COUNT = 8;

	private static final int SHAPE_OVAL = 0;
	private static final int SHAPE_RECT = 1;
	public static final int SHAPE_ROUND_RECT = 2;

	public static final int TYPE_CUSTOM = 0;
	private static final int TYPE_PHONE = 1;
	private static final int TYPE_PHONE_ARROWS = 2;
	private static final int TYPE_NUM_ARR = 3;
	private static final int TYPE_ARR_NUM = 4;
	private static final int TYPE_NUMBERS = 5;
	private static final int TYPE_ARROWS = 6;

	private static final float PHONE_KEY_ROWS = 5;
	private static final float PHONE_KEY_SCALE_X = 2.0f;
	private static final float PHONE_KEY_SCALE_Y = 0.75f;
	private static final long[] REPEAT_INTERVALS = {200, 400, 128, 128, 128, 128, 128};

	private static final int SCREEN = -1;
	private static final int KEY_NUM1 = 0;
	private static final int KEY_NUM2 = 1;
	private static final int KEY_NUM3 = 2;
	private static final int KEY_NUM4 = 3;
	private static final int KEY_NUM5 = 4;
	private static final int KEY_NUM6 = 5;
	private static final int KEY_NUM7 = 6;
	private static final int KEY_NUM8 = 7;
	private static final int KEY_NUM9 = 8;
	private static final int KEY_NUM0 = 9;
	private static final int KEY_STAR = 10;
	private static final int KEY_POUND = 11;
	private static final int KEY_SOFT_LEFT = 12;
	private static final int KEY_SOFT_RIGHT = 13;
	private static final int KEY_D = 14;
	private static final int KEY_C = 15;
	private static final int KEY_UP_LEFT = 16;
	private static final int KEY_UP = 17;
	private static final int KEY_UP_RIGHT = 18;
	private static final int KEY_LEFT = 19;
	private static final int KEY_RIGHT = 20;
	private static final int KEY_DOWN_LEFT = 21;
	private static final int KEY_DOWN = 22;
	private static final int KEY_DOWN_RIGHT = 23;
	private static final int KEY_FIRE = 24;
	private static final int KEY_A = 25;
	private static final int KEY_B = 26;
	private static final int KEY_MENU = 27;
	private static final int KEYBOARD_SIZE = 28;

	private static final int[] NAV_KEY_IDS = {
			KEY_UP, KEY_UP_RIGHT, KEY_RIGHT, KEY_DOWN_RIGHT,
			KEY_DOWN, KEY_DOWN_LEFT, KEY_LEFT, KEY_UP_LEFT
	};

	private static final float SCALE_SNAP_RADIUS = 0.05f;

	private static final int FEEDBACK_DURATION = 50;

	private final float[] keyScales = {
			1, 1,
			1, 1,
			1, 1,
			1, 1,
			1, 1,
			1, 1,
	};
	private final int[][] keyScaleGroups = {{
			KEY_UP_LEFT,
			KEY_UP,
			KEY_UP_RIGHT,
			KEY_LEFT,
			KEY_RIGHT,
			KEY_DOWN_LEFT,
			KEY_DOWN,
			KEY_DOWN_RIGHT
	}, {
			KEY_SOFT_LEFT,
			KEY_SOFT_RIGHT
	}, {
			KEY_A,
			KEY_B,
			KEY_C,
			KEY_D,
	}, {
			KEY_NUM1,
			KEY_NUM2,
			KEY_NUM3,
			KEY_NUM4,
			KEY_NUM5,
			KEY_NUM6,
			KEY_NUM7,
			KEY_NUM8,
			KEY_NUM9,
			KEY_NUM0,
			KEY_STAR,
			KEY_POUND
	}, {
			KEY_FIRE
	}, {
			KEY_MENU
	}};
	private final float[] individualScaleX = new float[KEYBOARD_SIZE];
	private final float[] individualScaleY = new float[KEYBOARD_SIZE];
	private final VirtualKey[] keypad = new VirtualKey[KEYBOARD_SIZE];
	private final Map<Integer, VirtualKey> associatedKeys = new HashMap<>();
	private final Map<VirtualKey, Integer> keyPointerCounts = new IdentityHashMap<>();
	private final Map<Integer, Integer> heldKeyCodeCounts = new HashMap<>();
	private final Set<Integer> capturedPointers = new HashSet<>();
	private final Set<Integer> joystickOwners = new HashSet<>();
	private final Map<Integer, PointF> joystickPointers = new HashMap<>();
	private final int[] snapStack = new int[KEYBOARD_SIZE];

	private final HandlerThread handlerThread;
	private final Handler handler;
	private final File saveFile;
	private final ProfileModel settings;
	private final RectF virtualScreen = new RectF();

	private Canvas target;
	private View overlayView;
	private boolean obscuresVirtualScreen;
	private boolean visible = true;
	private int layoutEditMode = LAYOUT_EOF;
	private int editedIndex = -1;
	private int editorPointerId = -1;
	private int navigationMode = NAVIGATION_DPAD;
	private boolean editingJoystickGroup;
	private boolean resizeEditing;
	private boolean cancelling;
	private volatile boolean disposed;
	private final RectF[] joystickStartRects = new RectF[NAV_DIRECTION_COUNT];
	private final float[] joystickStartScaleX = new float[NAV_DIRECTION_COUNT];
	private final float[] joystickStartScaleY = new float[NAV_DIRECTION_COUNT];
	private RectF joystickStartBounds;
	private float minimumKeySize;
	private float offsetX;
	private float offsetY;
	private float prevScaleX;
	private float prevScaleY;
	private RectF screen;
	private float keySize =
			Math.min(ContextHolder.getDisplayWidth(), ContextHolder.getDisplayHeight()) / 6.0f;
	private float snapRadius;
	private int layoutVariant;

	public VirtualKeyboard(ProfileModel settings) {
		Arrays.fill(individualScaleX, 1f);
		Arrays.fill(individualScaleY, 1f);
		this.settings = settings;
		this.saveFile = new File(settings.dir + Config.MIDLET_KEY_LAYOUT_FILE);

		for (int i = KEY_NUM1; i < 9; i++) {
			keypad[i] = new VirtualKey(Canvas.KEY_NUM1 + i, Integer.toString(1 + i));
		}

		keypad[KEY_NUM0] = new VirtualKey(Canvas.KEY_NUM0, "0");
		keypad[KEY_STAR] = new VirtualKey(Canvas.KEY_STAR, "*");
		keypad[KEY_POUND] = new VirtualKey(Canvas.KEY_POUND, "#");

		keypad[KEY_SOFT_LEFT] = new VirtualKey(Canvas.KEY_SOFT_LEFT, "L");
		keypad[KEY_SOFT_RIGHT] = new VirtualKey(Canvas.KEY_SOFT_RIGHT, "R");

		keypad[KEY_A] = new VirtualKey(SE_KEY_SPECIAL_GAMING_A, "A");
		keypad[KEY_B] = new VirtualKey(SE_KEY_SPECIAL_GAMING_B, "B");
		keypad[KEY_C] = new VirtualKey(Canvas.KEY_END, "C");
		keypad[KEY_D] = new VirtualKey(Canvas.KEY_SEND, "D");

		keypad[KEY_UP_LEFT] = new DualKey(Canvas.KEY_UP, Canvas.KEY_LEFT, ARROW_UP_LEFT);
		keypad[KEY_UP] = new VirtualKey(Canvas.KEY_UP, ARROW_UP);
		keypad[KEY_UP_RIGHT] = new DualKey(Canvas.KEY_UP, Canvas.KEY_RIGHT, ARROW_UP_RIGHT);

		keypad[KEY_LEFT] = new VirtualKey(Canvas.KEY_LEFT, ARROW_LEFT);
		keypad[KEY_RIGHT] = new VirtualKey(Canvas.KEY_RIGHT, ARROW_RIGHT);

		keypad[KEY_DOWN_LEFT] = new DualKey(Canvas.KEY_DOWN, Canvas.KEY_LEFT, ARROW_DOWN_LEFT);
		keypad[KEY_DOWN] = new VirtualKey(Canvas.KEY_DOWN, ARROW_DOWN);
		keypad[KEY_DOWN_RIGHT] = new DualKey(Canvas.KEY_DOWN, Canvas.KEY_RIGHT, ARROW_DOWN_RIGHT);

		keypad[KEY_FIRE] = new VirtualKey(Canvas.KEY_FIRE, "F");
		keypad[KEY_MENU] = new MenuKey();

		layoutVariant = readLayoutType();

		if (layoutVariant == -1) {
			layoutVariant = settings.vkType;
			if (layoutVariant == TYPE_CUSTOM) {
				layoutVariant = TYPE_NUM_ARR;
			}
		}
		resetLayout(layoutVariant);
		if (layoutVariant == TYPE_CUSTOM) {
			try {
				readLayout();
			} catch (IOException e) {
				e.printStackTrace();
				resetLayout(TYPE_NUM_ARR);
				layoutVariant = TYPE_NUM_ARR;
				saveLayout();
			}
		}
		handlerThread = new HandlerThread("MidletVirtualKeyboard");
		handlerThread.start();
		handler = new Handler(handlerThread.getLooper());
	}

	public void onLayoutChanged(int variant) {
		if (variant == TYPE_CUSTOM && isPhone()) {
			float min = screen.width();
			float max = screen.height();
			if (min > max) {
				float tmp = max;
				max = min;
				min = tmp;
			}

			float oldSize = min / 6.0f;
			float newSize = Math.min(oldSize, max / 12.0f);
			float s = oldSize / newSize;
			for (int i = 0; i < keyScales.length; i++) {
				keyScales[i] *= s;
			}
		}
		layoutVariant = variant;
		saveLayout();
		if (target != null && target.isShown()) {
			target.updateSize();
		}
	}

	private void resetLayout(int variant) {
		switch (variant) {
			case TYPE_PHONE -> {
				for (int j = 0, len = keyScales.length; j < len; ) {
					keyScales[j++] = PHONE_KEY_SCALE_X;
					keyScales[j++] = PHONE_KEY_SCALE_Y;
				}

				setSnap(KEY_NUM0, SCREEN, RectSnap.INT_SOUTH, true);
				setSnap(KEY_STAR, KEY_NUM0, RectSnap.EXT_WEST, true);
				setSnap(KEY_POUND, KEY_NUM0, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM8, KEY_NUM7, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM9, KEY_NUM8, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM4, KEY_NUM7, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM5, KEY_NUM4, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM6, KEY_NUM5, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM1, KEY_NUM4, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM2, KEY_NUM1, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST, true);
				setSnap(KEY_SOFT_LEFT, KEY_NUM1, RectSnap.EXT_NORTH, true);
				setSnap(KEY_FIRE, KEY_NUM2, RectSnap.EXT_NORTH, true);
				setSnap(KEY_SOFT_RIGHT, KEY_NUM3, RectSnap.EXT_NORTH, true);

				setSnap(KEY_A, SCREEN, RectSnap.INT_NORTHWEST, false);
				setSnap(KEY_B, SCREEN, RectSnap.INT_NORTHEAST, false);
				setSnap(KEY_C, KEY_A, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_D, KEY_B, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_UP_LEFT, KEY_C, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_UP, KEY_C, RectSnap.EXT_SOUTHEAST, false);
				setSnap(KEY_UP_RIGHT, KEY_D, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_LEFT, KEY_UP_LEFT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_MENU, KEY_UP, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN_LEFT, KEY_LEFT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN, KEY_MENU, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN_RIGHT, KEY_RIGHT, RectSnap.EXT_SOUTH, false);
			}
			case TYPE_PHONE_ARROWS -> {
				for (int j = 0, len = keyScales.length; j < len; ) {
					keyScales[j++] = PHONE_KEY_SCALE_X;
					keyScales[j++] = PHONE_KEY_SCALE_Y;
				}

				setSnap(KEY_NUM0, SCREEN, RectSnap.INT_SOUTH, true);
				setSnap(KEY_STAR, KEY_NUM0, RectSnap.EXT_WEST, true);
				setSnap(KEY_POUND, KEY_NUM0, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH, true);
				setSnap(KEY_DOWN, KEY_NUM7, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM9, KEY_DOWN, RectSnap.EXT_EAST, true);
				setSnap(KEY_LEFT, KEY_NUM7, RectSnap.EXT_NORTH, true);
				setSnap(KEY_FIRE, KEY_LEFT, RectSnap.EXT_EAST, true);
				setSnap(KEY_RIGHT, KEY_FIRE, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM1, KEY_LEFT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_UP, KEY_NUM1, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM3, KEY_UP, RectSnap.EXT_EAST, true);
				setSnap(KEY_SOFT_LEFT, KEY_NUM1, RectSnap.EXT_NORTH, true);
				setSnap(KEY_MENU, KEY_UP, RectSnap.EXT_NORTH, true);
				setSnap(KEY_SOFT_RIGHT, KEY_NUM3, RectSnap.EXT_NORTH, true);

				setSnap(KEY_A, SCREEN, RectSnap.INT_NORTHWEST, false);
				setSnap(KEY_B, SCREEN, RectSnap.INT_NORTHEAST, false);
				setSnap(KEY_C, KEY_A, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_D, KEY_B, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_UP_LEFT, KEY_C, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM2, KEY_C, RectSnap.EXT_SOUTHEAST, false);
				setSnap(KEY_UP_RIGHT, KEY_D, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM4, KEY_UP_LEFT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM5, KEY_NUM2, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM6, KEY_UP_RIGHT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN_LEFT, KEY_NUM4, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN_RIGHT, KEY_NUM6, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM8, KEY_NUM5, RectSnap.EXT_SOUTH, false);
			}
			// case TYPE_NUM_ARR,
			default -> {
				Arrays.fill(keyScales, 1.0f);

				setSnap(KEY_DOWN_RIGHT, SCREEN, RectSnap.INT_SOUTHEAST, true);
				setSnap(KEY_DOWN, KEY_DOWN_RIGHT, RectSnap.EXT_WEST, true);
				setSnap(KEY_DOWN_LEFT, KEY_DOWN, RectSnap.EXT_WEST, true);
				setSnap(KEY_LEFT, KEY_DOWN_LEFT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_RIGHT, KEY_DOWN_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_UP_RIGHT, KEY_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_UP, KEY_UP_RIGHT, RectSnap.EXT_WEST, true);
				setSnap(KEY_UP_LEFT, KEY_UP, RectSnap.EXT_WEST, true);
				setSnap(KEY_FIRE, KEY_DOWN_RIGHT, RectSnap.EXT_NORTHWEST, true);
				setSnap(KEY_SOFT_LEFT, KEY_UP_LEFT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_SOFT_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_STAR, SCREEN, RectSnap.INT_SOUTHWEST, true);
				setSnap(KEY_NUM0, KEY_STAR, RectSnap.EXT_EAST, true);
				setSnap(KEY_POUND, KEY_NUM0, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM8, KEY_NUM7, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM9, KEY_NUM8, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM4, KEY_NUM7, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM5, KEY_NUM4, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM6, KEY_NUM5, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM1, KEY_NUM4, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM2, KEY_NUM1, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST, true);

				setSnap(KEY_D, KEY_NUM1, RectSnap.EXT_NORTH, false);
				setSnap(KEY_C, KEY_NUM3, RectSnap.EXT_NORTH, false);
				setSnap(KEY_A, SCREEN, RectSnap.INT_NORTHWEST, false);
				setSnap(KEY_B, SCREEN, RectSnap.INT_NORTHEAST, false);
				setSnap(KEY_MENU, KEY_UP, RectSnap.EXT_NORTH, false);
			}
			case TYPE_ARR_NUM -> {
				Arrays.fill(keyScales, 1);

				setSnap(KEY_DOWN_LEFT, SCREEN, RectSnap.INT_SOUTHWEST, true);
				setSnap(KEY_DOWN, KEY_DOWN_LEFT, RectSnap.EXT_EAST, true);
				setSnap(KEY_DOWN_RIGHT, KEY_DOWN, RectSnap.EXT_EAST, true);
				setSnap(KEY_LEFT, KEY_DOWN_LEFT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_RIGHT, KEY_DOWN_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_UP_RIGHT, KEY_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_UP, KEY_UP_RIGHT, RectSnap.EXT_WEST, true);
				setSnap(KEY_UP_LEFT, KEY_UP, RectSnap.EXT_WEST, true);
				setSnap(KEY_FIRE, KEY_DOWN_RIGHT, RectSnap.EXT_NORTHWEST, true);
				setSnap(KEY_SOFT_LEFT, KEY_UP_LEFT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_SOFT_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_POUND, SCREEN, RectSnap.INT_SOUTHEAST, true);
				setSnap(KEY_NUM0, KEY_POUND, RectSnap.EXT_WEST, true);
				setSnap(KEY_STAR, KEY_NUM0, RectSnap.EXT_WEST, true);
				setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM8, KEY_NUM7, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM9, KEY_NUM8, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM4, KEY_NUM7, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM5, KEY_NUM4, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM6, KEY_NUM5, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM1, KEY_NUM4, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM2, KEY_NUM1, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST, true);

				setSnap(KEY_D, KEY_NUM1, RectSnap.EXT_NORTH, false);
				setSnap(KEY_C, KEY_NUM3, RectSnap.EXT_NORTH, false);
				setSnap(KEY_A, SCREEN, RectSnap.INT_NORTHWEST, false);
				setSnap(KEY_B, SCREEN, RectSnap.INT_NORTHEAST, false);
				setSnap(KEY_MENU, KEY_UP, RectSnap.EXT_NORTH, false);
			}
			case TYPE_NUMBERS -> {
				Arrays.fill(keyScales, 1);

				setSnap(KEY_NUM0, SCREEN, RectSnap.INT_SOUTH, true);
				setSnap(KEY_STAR, KEY_NUM0, RectSnap.EXT_WEST, true);
				setSnap(KEY_POUND, KEY_NUM0, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM8, KEY_NUM7, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM9, KEY_NUM8, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM4, KEY_NUM7, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM5, KEY_NUM4, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM6, KEY_NUM5, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM1, KEY_NUM4, RectSnap.EXT_NORTH, true);
				setSnap(KEY_NUM2, KEY_NUM1, RectSnap.EXT_EAST, true);
				setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST, true);
				setSnap(KEY_SOFT_LEFT, KEY_NUM1, RectSnap.EXT_WEST, true);
				setSnap(KEY_SOFT_RIGHT, KEY_NUM3, RectSnap.EXT_EAST, true);

				setSnap(KEY_UP, SCREEN, RectSnap.INT_NORTH, false);
				setSnap(KEY_UP_LEFT, KEY_UP, RectSnap.EXT_WEST, false);
				setSnap(KEY_UP_RIGHT, KEY_UP, RectSnap.EXT_EAST, false);
				setSnap(KEY_FIRE, KEY_UP, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_LEFT, KEY_UP_LEFT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN_LEFT, KEY_LEFT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN_RIGHT, KEY_RIGHT, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_DOWN, KEY_DOWN_LEFT, RectSnap.EXT_EAST, false);
				setSnap(KEY_A, KEY_NUM4, RectSnap.EXT_WEST, false);
				setSnap(KEY_B, KEY_NUM6, RectSnap.EXT_EAST, false);
				setSnap(KEY_C, KEY_NUM7, RectSnap.EXT_WEST, false);
				setSnap(KEY_D, KEY_NUM9, RectSnap.EXT_EAST, false);
				setSnap(KEY_MENU, SCREEN, RectSnap.INT_NORTHEAST, false);
			}
			case TYPE_ARROWS -> {
				Arrays.fill(keyScales, 1);

				setSnap(KEY_DOWN, SCREEN, RectSnap.INT_SOUTH, true);
				setSnap(KEY_DOWN_RIGHT, KEY_DOWN, RectSnap.EXT_EAST, true);
				setSnap(KEY_DOWN_LEFT, KEY_DOWN, RectSnap.EXT_WEST, true);
				setSnap(KEY_LEFT, KEY_DOWN_LEFT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_RIGHT, KEY_DOWN_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_UP_RIGHT, KEY_RIGHT, RectSnap.EXT_NORTH, true);
				setSnap(KEY_UP, KEY_UP_RIGHT, RectSnap.EXT_WEST, true);
				setSnap(KEY_UP_LEFT, KEY_UP, RectSnap.EXT_WEST, true);
				setSnap(KEY_FIRE, KEY_DOWN_RIGHT, RectSnap.EXT_NORTHWEST, true);
				setSnap(KEY_SOFT_LEFT, KEY_UP_LEFT, RectSnap.EXT_WEST, true);
				setSnap(KEY_SOFT_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_EAST, true);

				setSnap(KEY_NUM1, KEY_NUM2, RectSnap.EXT_WEST, false);
				setSnap(KEY_NUM2, SCREEN, RectSnap.INT_NORTH, false);
				setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST, false);
				setSnap(KEY_NUM4, KEY_NUM1, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM5, KEY_NUM2, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM6, KEY_NUM3, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM7, KEY_NUM4, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM8, KEY_NUM5, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM9, KEY_NUM6, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_STAR, KEY_NUM7, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_NUM0, KEY_NUM8, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_POUND, KEY_NUM9, RectSnap.EXT_SOUTH, false);
				setSnap(KEY_A, KEY_LEFT, RectSnap.EXT_WEST, false);
				setSnap(KEY_B, KEY_RIGHT, RectSnap.EXT_EAST, false);
				setSnap(KEY_C, KEY_DOWN_LEFT, RectSnap.EXT_WEST, false);
				setSnap(KEY_D, KEY_DOWN_RIGHT, RectSnap.EXT_EAST, false);
				setSnap(KEY_MENU, SCREEN, RectSnap.INT_NORTHEAST, false);
			}
		}
	}

	public int getLayout() {
		return layoutVariant;
	}

	private static boolean isFinite(float value) {
		return !Float.isNaN(value) && !Float.isInfinite(value);
	}

	public int getNavigationMode() {
		return navigationMode;
	}

	public void setNavigationMode(int mode) {
		if (mode != NAVIGATION_DPAD && mode != NAVIGATION_JOYSTICK) {
			throw new IllegalArgumentException("Unknown navigation mode: " + mode);
		}
		if (navigationMode == mode) {
			return;
		}
		releaseAllPointers(true);
		navigationMode = mode;
		if (screen != null) {
			snapKeys();
		}
		if (layoutVariant == TYPE_CUSTOM) {
			saveLayout();
		}
		if (overlayView != null) {
			overlayView.postInvalidate();
		}
	}

	public int getAlpha() {
		return Math.max(0, Math.min(255, settings.vkAlpha));
	}

	public void setAlpha(int alpha) {
		settings.vkAlpha = Math.max(0, Math.min(255, alpha));
		settings.vkForceOpacity = false;
		ProfilesManager.saveConfig(settings);
		if (overlayView != null) {
			overlayView.postInvalidate();
		}
	}

	public void showControlEditor() {
		setLayoutEditMode(LAYOUT_CONTROL_EDITOR);
	}

	public void finishControlEditor() {
		setLayoutEditMode(LAYOUT_EOF);
		onLayoutChanged(TYPE_CUSTOM);
	}

	public boolean checkPointerHandled(int pointerId) {
		return capturedPointers.contains(pointerId);
	}

	public void dispose() {
		if (disposed) {
			return;
		}
		cancel();
		disposed = true;
		handler.removeCallbacksAndMessages(null);
		handlerThread.quitSafely();
		overlayView = null;
		target = null;
	}

	public float getPhoneKeyboardHeight(float w, float h) {
		return PHONE_KEY_ROWS * getKeySize(w, h) * PHONE_KEY_SCALE_Y;
	}

	public void setLayout(int variant) {
		releaseAllPointers(false);
		Arrays.fill(individualScaleX, 1f);
		Arrays.fill(individualScaleY, 1f);
		navigationMode = NAVIGATION_DPAD;
		resetLayout(variant);
		if (variant == TYPE_CUSTOM) {
			try {
				readLayout();
			} catch (IOException ioe) {
				ioe.printStackTrace();
				resetLayout(layoutVariant);
				return;
			}
		}
		layoutVariant = variant;
		onLayoutChanged(variant);
		for (int group = 0; group < keyScaleGroups.length; group++) {
			resizeKeyGroup(group);
		}
		snapKeys();
		overlayView.postInvalidate();
		if (target != null && target.isShown()) {
			target.updateSize();
		}
	}

	private void saveLayout() {
		try (RandomAccessFile raf = new RandomAccessFile(saveFile, "rw")) {
			int variant = layoutVariant;
			if (variant != TYPE_CUSTOM && raf.length() > 16) {
				try {
					if (raf.readInt() != LAYOUT_SIGNATURE) {
						throw new IOException("file signature not found");
					}
					int version = raf.readInt();
					if (version < 1 || version > LAYOUT_VERSION) {
						throw new IOException("incompatible file version");
					}
					loop:while (true) {
						int block = raf.readInt();
						int length = raf.readInt();
						switch (block) {
							case LAYOUT_EOF:
								raf.seek(raf.getFilePointer() - 8);
								raf.writeInt(LAYOUT_TYPE);
								raf.writeInt(1);
								raf.write(variant);
								raf.writeInt(LAYOUT_EOF);
								raf.writeInt(0);
								return;
							case LAYOUT_TYPE:
								raf.write(variant);
								return;
							case LAYOUT_KEYS:
								if (version >= 2) {
									int count = raf.readInt();
									length = count * 21;
								}
							default:
								if (raf.skipBytes(length) != length) {
									break loop;
								}
								break;
						}
					}
				} catch (IOException e) {
					e.printStackTrace();
				}
			}
			raf.seek(0);
			raf.writeInt(LAYOUT_SIGNATURE);
			raf.writeInt(LAYOUT_VERSION);
			raf.writeInt(LAYOUT_TYPE);
			raf.writeInt(1);
			raf.write(variant);
			if (variant != TYPE_CUSTOM) {
				raf.writeInt(LAYOUT_EOF);
				raf.writeInt(0);
				raf.setLength(raf.getFilePointer());
				return;
			}
			raf.writeInt(LAYOUT_KEYS);
			raf.writeInt(keypad.length * 21 + 4);
			raf.writeInt(keypad.length);
			for (VirtualKey key : keypad) {
				raf.writeInt(key.hashCode());
				raf.writeBoolean(key.visible);
				raf.writeInt(key.snapOrigin);
				raf.writeInt(key.snapMode);
				PointF snapOffset = key.snapOffset;
				raf.writeFloat(snapOffset.x);
				raf.writeFloat(snapOffset.y);
			}
			raf.writeInt(LAYOUT_SCALES);
			raf.writeInt(keyScales.length * 4 + 4);
			raf.writeInt(keyScales.length);
			for (float keyScale : keyScales) {
				raf.writeFloat(keyScale);
			}
			raf.writeInt(LAYOUT_CONTROL_SETTINGS);
			raf.writeInt(8 + KEYBOARD_SIZE * 8);
			raf.writeInt(KEYBOARD_SIZE);
			for (int i = 0; i < KEYBOARD_SIZE; i++) {
				raf.writeFloat(individualScaleX[i]);
				raf.writeFloat(individualScaleY[i]);
			}
			raf.writeInt(navigationMode);
			raf.writeInt(LAYOUT_EOF);
			raf.writeInt(0);
			raf.setLength(raf.getFilePointer());
		} catch (IOException e) {
			e.printStackTrace();
		}
	}

	private int readLayoutType() {
		try (DataInputStream dis = new DataInputStream(new FileInputStream(saveFile))) {
			if (dis.readInt() != LAYOUT_SIGNATURE) {
				throw new IOException("file signature not found");
			}
			int version = dis.readInt();
			if (version < 1 || version > LAYOUT_VERSION) {
				throw new IOException("incompatible file version");
			}
			int custom = 0;
			while (true) {
				int block = dis.readInt();
				int length = dis.readInt();
				switch (block) {
					case LAYOUT_EOF -> {
						return custom == 3 ? 0 : -1;
					}
					case LAYOUT_TYPE -> {
						return dis.read();
					}
					case LAYOUT_KEYS -> {
						if (version >= 2) {
							int count = dis.readInt();
							length = count * 21;
						}
						if (dis.skipBytes(length) != length) {
							return -1;
						}
						custom |= 1;
					}
					case LAYOUT_SCALES -> {
						if (dis.skipBytes(length) != length) {
							return -1;
						}
						custom |= 2;
					}
					default -> {
						if (dis.skipBytes(length) != length) {
							return -1;
						}
					}
				}
			}
		} catch (FileNotFoundException e) {
			Log.w(TAG, "readLayoutType() threw an FileNotFoundException: " + e.getMessage());
		} catch (IOException e) {
			e.printStackTrace();
		}
		return -1;
	}

	private void readLayout() throws IOException {
		try (DataInputStream dis = new DataInputStream(new FileInputStream(saveFile))) {
			if (dis.readInt() != LAYOUT_SIGNATURE) {
				throw new IOException("file signature not found");
			}
			int version = dis.readInt();
			if (version < 1 || version > LAYOUT_VERSION) {
				throw new IOException("incompatible file version");
			}
			while (true) {
				int block = dis.readInt();
				int length = dis.readInt();
				int count;
				switch (block) {
					case LAYOUT_EOF -> {
						return;
					}
					case LAYOUT_KEYS -> {
						count = dis.readInt();
						for (int i = 0; i < count; i++) {
							int hash = dis.readInt();
							boolean found = false;
							for (VirtualKey key : keypad) {
								if (key.hashCode() == hash) {
									if (version >= 2) {
										key.visible = dis.readBoolean();
									}
									key.snapOrigin = dis.readInt();
									key.snapMode = dis.readInt();
									key.snapOffset.x = dis.readFloat();
									key.snapOffset.y = dis.readFloat();
									found = true;
									break;
								}
							}
							if (!found) {
								dis.skipBytes(version >= 2 ? 17 : 16);
							}
						}
					}
					case LAYOUT_SCALES -> {
						count = dis.readInt();
						if (version >= 3) {
							for (int i = 0; i < count; i++) {
								keyScales[i] = dis.readFloat();
							}
						} else if (count * 2 <= keyScales.length) {
							for (int i = 0, len = count * 2; i < len; ) {
								float v = dis.readFloat();
								keyScales[i++] = v;
								keyScales[i++] = v;
							}
						} else {
							dis.skipBytes(count * 4);
						}
					}
					case LAYOUT_CONTROL_SETTINGS -> {
						count = dis.readInt();
						for (int i = 0; i < count; i++) {
							float scaleX = dis.readFloat();
							float scaleY = dis.readFloat();
							if (i < KEYBOARD_SIZE && isFinite(scaleX) && isFinite(scaleY)) {
								individualScaleX[i] = VirtualControlGeometry.clamp(scaleX, 0.1f, 4f);
								individualScaleY[i] = VirtualControlGeometry.clamp(scaleY, 0.1f, 4f);
							}
						}
						int mode = dis.readInt();
						if (mode == NAVIGATION_DPAD || mode == NAVIGATION_JOYSTICK) {
							navigationMode = mode;
						}
					}
					default -> dis.skipBytes(length);
				}
			}
		}
	}

	public String[] getKeyNames() {
		String[] names = new String[KEYBOARD_SIZE];
		for (int i = 0; i < KEYBOARD_SIZE; i++) {
			names[i] = keypad[i].label;
		}
		return names;
	}

	public boolean[] getKeysVisibility() {
		boolean[] states = new boolean[KEYBOARD_SIZE];
		for (int i = 0; i < KEYBOARD_SIZE; i++) {
			states[i] = !keypad[i].visible;
		}
		return states;
	}

	public void setKeysVisibility(boolean[] states) {
		for (int i = 0; i < KEYBOARD_SIZE; i++) {
			keypad[i].visible = !states[i];
		}
		overlayView.postInvalidate();
	}

	@Override
	public void setTarget(Canvas canvas) {
		if (target != canvas) releaseAllPointers(true);
		target = canvas;
		highlightGroup(-1);
	}

	private void setSnap(int key, int origin, int mode, boolean visible) {
		VirtualKey vKey = keypad[key];
		vKey.snapOrigin = origin;
		vKey.snapMode = mode;
		vKey.snapOffset.set(0, 0);
		vKey.snapValid = false;
		vKey.visible = visible;
	}

	private boolean findSnap(int target, int origin) {
		VirtualKey tk = keypad[target];
		VirtualKey ok = keypad[origin];
		tk.snapMode = RectSnap.getSnap(tk.rect, ok.rect, snapRadius, RectSnap.COARSE_MASK, true);
		if (tk.snapMode != RectSnap.NO_SNAP) {
			tk.snapOrigin = origin;
			tk.snapOffset.set(0, 0);
			for (int i = 0; i < keypad.length; i++) {
				origin = keypad[origin].snapOrigin;
				if (origin == SCREEN) {
					return true;
				}
			}
		}
		return false;
	}

	private void snapKey(int key, int level) {
		if (level >= snapStack.length) {
			Log.d(TAG, "Snap loop detected: ");
			for (int i = 1; i < snapStack.length; i++) {
				System.out.print(snapStack[i]);
				System.out.print(", ");
			}
			Log.d(TAG, String.valueOf(key));
			return;
		}
		snapStack[level] = key;
		VirtualKey vKey = keypad[key];
		if (vKey.snapOrigin == SCREEN) {
			RectSnap.snap(vKey.rect, screen, vKey.snapMode, vKey.snapOffset);
		} else {
			if (!keypad[vKey.snapOrigin].snapValid) {
				snapKey(vKey.snapOrigin, level + 1);
			}
			RectSnap.snap(vKey.rect, keypad[vKey.snapOrigin].rect,
					vKey.snapMode, vKey.snapOffset);
		}
		vKey.snapValid = true;
	}

	private void snapKeys() {
		obscuresVirtualScreen = false;
		for (int i = 0; i < keypad.length; i++) {
			snapKey(i, 0);
			VirtualKey key = keypad[i];
			RectF rect = key.rect;
			key.corners = (int) (Math.min(rect.width(), rect.height()) * 0.25F);
			if (RectF.intersects(rect, virtualScreen)) {
				if (key.visible) {
					obscuresVirtualScreen = true;
				}
				key.opaque = false;
			} else {
				key.opaque = settings.vkForceOpacity;
			}
		}
		if (navigationMode == NAVIGATION_JOYSTICK && layoutEditMode == LAYOUT_EOF) {
			relocateFireOutsideJoystick();
		}
	}

	private void anchorKeyToScreen(int id) {
		VirtualKey key = keypad[id];
		key.snapOrigin = SCREEN;
		key.snapMode = RectSnap.getSnap(key.rect, screen, key.snapOffset);
		key.snapValid = true;
	}

	private void relocateFireOutsideJoystick() {
		if (screen == null || !keypad[KEY_FIRE].visible) return;
		RectF nav = getNavigationBounds(), fire = keypad[KEY_FIRE].rect;
		if (!RectF.intersects(nav, fire)) return;
		ArrayList<float[]> obstacles = new ArrayList<>();
		obstacles.add(new float[]{nav.left-screen.left,nav.top-screen.top,nav.right-screen.left,nav.bottom-screen.top});
		for (int i=0;i<keypad.length;i++) if (i!=KEY_FIRE && !isNavigationKey(i) && keypad[i].visible) {
			RectF r=keypad[i].rect;
			obstacles.add(new float[]{r.left-screen.left,r.top-screen.top,r.right-screen.left,r.bottom-screen.top});
		}
		float[] position=VirtualControlGeometry.findFreePosition(fire.left-screen.left,fire.top-screen.top,
				fire.width(),fire.height(),screen.width(),screen.height(),obstacles.toArray(new float[0][]));
		if (position != null) {fire.offsetTo(position[0]+screen.left,position[1]+screen.top);anchorKeyToScreen(KEY_FIRE);}
	}

	public boolean isPhone() {
		return layoutVariant == TYPE_PHONE || layoutVariant == TYPE_PHONE_ARROWS;
	}

	private void highlightGroup(int group) {
		for (VirtualKey aKeypad : keypad) {
			aKeypad.selected = false;
		}
		if (group >= 0) {
			for (int key = 0; key < keyScaleGroups[group].length; key++) {
				keypad[keyScaleGroups[group][key]].selected = true;
			}
		}
	}

	public int getLayoutEditMode() {
		return layoutEditMode;
	}

	public void setLayoutEditMode(int mode) {
		if (mode != LAYOUT_EOF && mode != LAYOUT_KEYS && mode != LAYOUT_SCALES
				&& mode != LAYOUT_CONTROL_EDITOR) {
			throw new IllegalArgumentException("Unknown layout edit mode: " + mode);
		}
		releaseAllPointers(true);
		layoutEditMode = mode;
		if (mode == LAYOUT_EOF && navigationMode == NAVIGATION_JOYSTICK) relocateFireOutsideJoystick();
		editedIndex = -1;
		editorPointerId = -1;
		editingJoystickGroup = false;
		resizeEditing = false;
		highlightGroup(mode == LAYOUT_SCALES ? 0 : -1);
		handler.removeCallbacks(this);
		visible = true;
		if (overlayView != null) {
			overlayView.postInvalidate();
		}
		if (mode == LAYOUT_EOF) {
			hide();
		}
	}

	private void resizeKey(int key, float w, float h) {
		VirtualKey vKey = keypad[key];
		vKey.resize(w, h);
		vKey.snapValid = false;
	}

	private void resizeKeyGroup(int group) {
		float sizeX = keySize * keyScales[group * 2];
		float sizeY = keySize * keyScales[group * 2 + 1];
		for (int key : keyScaleGroups[group]) {
			resizeKey(key, sizeX * individualScaleX[key], sizeY * individualScaleY[key]);
		}
	}

	@Override
	public void resize(RectF screen, float left, float top, float right, float bottom) {
		this.screen = screen;
		virtualScreen.set(left, top, right, bottom);
		snapRadius = keyScales[0];
		for (int i = 1; i < keyScales.length; i++) {
			if (keyScales[i] < snapRadius) {
				snapRadius = keyScales[i];
			}
		}

		float keySize = getKeySize(screen.width(), screen.height());
		snapRadius = keySize * snapRadius / 8;
		this.keySize = keySize;
		for (int group = 0; group < keyScaleGroups.length; group++) {
			resizeKeyGroup(group);
		}
		snapKeys();
		overlayView.postInvalidate();
		int delay = settings.vkHideDelay;
		if (delay > 0 && obscuresVirtualScreen && layoutEditMode == LAYOUT_EOF) {
			if (!associatedKeys.isEmpty()) return;
			handler.postDelayed(this, delay);
		}
	}

	private float getKeySize(float screenWidth, float screenHeight) {
		if (isPhone()) {
			return screenWidth / 6.0f;
		} else if (screenWidth > screenHeight) {
			return Math.min(screenWidth / 12.0f, screenHeight / 6.0f);
		} else {
			return Math.min(screenWidth / 6.0f, screenHeight / 12.0f);
		}
	}

	@Override
	public void paint(CanvasWrapper g) {
		if (!visible || (layoutEditMode == LAYOUT_EOF && settings.vkAlpha <= 0)) {
			return;
		}
		boolean showJoystick = navigationMode == NAVIGATION_JOYSTICK
				&& layoutEditMode != LAYOUT_KEYS && layoutEditMode != LAYOUT_SCALES;
		if (showJoystick) {
			drawJoystick(g);
		}
		for (int i = 0; i < keypad.length; i++) {
			VirtualKey key = keypad[i];
			if (key.visible && !(showJoystick && isNavigationKey(i))) {
				key.paint(g);
			}
		}
		if (layoutEditMode == LAYOUT_CONTROL_EDITOR) {
			if (navigationMode == NAVIGATION_JOYSTICK) {
				drawEditorBounds(g, getNavigationBounds(), true);
			} else if (editedIndex >= 0) {
				drawEditorBounds(g, keypad[editedIndex].rect, false);
			}
			drawEditorHint(g);
		}
	}

	private boolean isNavigationKey(int keyId) {
		for (int navKeyId : NAV_KEY_IDS) {
			if (navKeyId == keyId) {
				return true;
			}
		}
		return false;
	}

	private RectF getNavigationBounds() {
		RectF bounds = new RectF(keypad[NAV_KEY_IDS[0]].rect);
		for (int i = 1; i < NAV_DIRECTION_COUNT; i++) {
			bounds.union(keypad[NAV_KEY_IDS[i]].rect);
		}
		return bounds;
	}

	private int colorWithAlpha(int color, int alpha) {
		return (Math.max(0, Math.min(255, alpha)) << 24) | (color & 0x00FFFFFF);
	}

	private void drawJoystick(CanvasWrapper g) {
		RectF bounds = getNavigationBounds();
		float radius = Math.max(1f, Math.min(bounds.width(), bounds.height()) * 0.49f);
		float cx = bounds.centerX();
		float cy = bounds.centerY();
		RectF circle = new RectF(cx - radius, cy - radius, cx + radius, cy + radius);
		int alpha = layoutEditMode == LAYOUT_EOF ? getAlpha() : 150;
		g.setFillColor(colorWithAlpha(settings.vkBgColor, alpha));
		g.setDrawColor(colorWithAlpha(settings.vkOutlineColor, Math.max(alpha, 128)));
		g.fillArc(circle, 0, 360);
		g.drawArc(circle, 0, 360);

		String[] arrows = {ARROW_UP, ARROW_UP_RIGHT, ARROW_RIGHT, ARROW_DOWN_RIGHT,
				ARROW_DOWN, ARROW_DOWN_LEFT, ARROW_LEFT, ARROW_UP_LEFT};
		float arrowRadius = radius * 0.68f;
		float originalTextHeight = Math.max(1f, g.getTextHeight());
		g.setTextScale(Math.max(0.75f, radius * 0.42f / originalTextHeight));
		for (int i = 0; i < NAV_DIRECTION_COUNT; i++) {
			double angle = Math.toRadians(i * 45f - 90f);
			float x = cx + (float) Math.cos(angle) * arrowRadius;
			float y = cy + (float) Math.sin(angle) * arrowRadius;
			int color = keypad[NAV_KEY_IDS[i]].selected
					? settings.vkFgColorSelected : settings.vkFgColor;
			g.setTextColor(colorWithAlpha(color, alpha));
			g.drawString(arrows[i], x, y);
		}
		g.setTextScale(1f);
		g.setFillColor(colorWithAlpha(settings.vkBgColorSelected, alpha));
		if (joystickPointers.isEmpty()) {
			float thumb = radius * 0.25f;
			RectF neutral = new RectF(cx - thumb, cy - thumb, cx + thumb, cy + thumb);
			g.fillArc(neutral, 0, 360);
		} else {
			for (PointF point : joystickPointers.values()) {
				float dx = point.x - cx;
				float dy = point.y - cy;
				float distance = (float) Math.sqrt(dx * dx + dy * dy);
				float maximum = radius * 0.48f;
				if (distance > maximum && distance > 0f) {
					dx *= maximum / distance;
					dy *= maximum / distance;
				}
				float thumb = radius * 0.25f;
				RectF knob = new RectF(cx + dx - thumb, cy + dy - thumb,
						cx + dx + thumb, cy + dy + thumb);
				g.fillArc(knob, 0, 360);
			}
		}
	}

	private void drawEditorBounds(CanvasWrapper g, RectF rect, boolean oval) {
		g.setDrawColor(0xE0FFFFFF);
		if (oval) {
			g.drawArc(rect, 0, 360);
		} else {
			g.drawRoundRect(rect, Math.max(4, keypad[editedIndex].corners),
					Math.max(4, keypad[editedIndex].corners));
		}
		float handle = Math.max(10f, Math.min(rect.width(), rect.height()) * 0.1f);
		RectF corner = new RectF(rect.right - handle, rect.bottom - handle,
				rect.right + handle, rect.bottom + handle);
		g.setFillColor(0xE040B8FF);
		g.fillArc(corner, 0, 360);
		g.setDrawColor(0xFFFFFFFF);
		g.drawArc(corner, 0, 360);
	}

	private void drawEditorHint(CanvasWrapper g) {
		g.setTextScale(0.75f);
		String hint = "EDIT CONTROLS  ·  drag to move / corner to resize";
		float y = screen.top + g.getTextHeight();
		g.setFillColor(0xA0202020);
		RectF badge = new RectF(screen.centerX() - screen.width() * 0.38f,
				screen.top + 4f, screen.centerX() + screen.width() * 0.38f,
				screen.top + g.getTextHeight() + 12f);
		g.fillRoundRect(badge, 10, 10);
		g.setTextColor(0xFFFFFFFF);
		g.drawString(hint, screen.centerX(), y + 8f);
		g.setTextScale(1f);
	}

	private void pressKeyCode(int keyCode) {
		int count = heldKeyCodeCounts.getOrDefault(keyCode, 0);
		heldKeyCodeCounts.put(keyCode, count + 1);
		if (count == 0 && target != null) {
			target.postKeyPressed(keyCode);
		}
	}

	private void releaseKeyCode(int keyCode) {
		Integer count = heldKeyCodeCounts.get(keyCode);
		if (count == null) {
			return;
		}
		if (count <= 1) {
			heldKeyCodeCounts.remove(keyCode);
			if (target != null) {
				target.postKeyReleased(keyCode);
			}
		} else {
			heldKeyCodeCounts.put(keyCode, count - 1);
		}
	}

	private boolean startPointerKey(int pointer, VirtualKey key) {
		if (key == null || !key.visible) {
			releasePointerKey(pointer);
			return false;
		}
		if (associatedKeys.get(pointer) == key) {
			capturedPointers.add(pointer);
			return true;
		}
		VirtualKey previous = associatedKeys.get(pointer);
		int commonFirst = previous != null && !(previous instanceof MenuKey)
				&& hasKeyCode(key, previous.keyCode) ? previous.keyCode : 0;
		int commonSecond = previous instanceof DualKey
				&& hasKeyCode(key, ((DualKey) previous).secondKeyCode) ? ((DualKey) previous).secondKeyCode : 0;
		// Keep shared directions held while changing a diagonal's repeat owner.
		if (commonFirst != 0) pressKeyCode(commonFirst);
		if (commonSecond != 0) pressKeyCode(commonSecond);
		releasePointerKey(pointer);
		associatedKeys.put(pointer, key);
		capturedPointers.add(pointer);
		int count = keyPointerCounts.getOrDefault(key, 0);
		keyPointerCounts.put(key, count + 1);
		if (count == 0) {
			key.onDown();
		}
		if (commonFirst != 0) releaseKeyCode(commonFirst);
		if (commonSecond != 0) releaseKeyCode(commonSecond);
		return true;
	}

	private boolean hasKeyCode(VirtualKey key, int code) {
		return !(key instanceof MenuKey) && (key.keyCode == code
				|| (key instanceof DualKey && ((DualKey) key).secondKeyCode == code));
	}

	private void releasePointerKey(int pointer) {
		VirtualKey key = associatedKeys.remove(pointer);
		joystickPointers.remove(pointer);
		if (key == null) {
			return;
		}
		Integer count = keyPointerCounts.get(key);
		if (count == null || count <= 1) {
			keyPointerCounts.remove(key);
			if (cancelling && key instanceof MenuKey) {
				key.selected = false;
				handler.removeCallbacks(key);
			} else {
				key.onUp();
			}
		} else {
			keyPointerCounts.put(key, count - 1);
		}
	}

	private void releaseAllPointers(boolean cancelled) {
		cancelling = cancelled;
		for (int pointer : new ArrayList<>(associatedKeys.keySet())) {
			releasePointerKey(pointer);
		}
		cancelling = false;
		for (VirtualKey key : keypad) {
			if (key != null) {
				handler.removeCallbacks(key);
				key.selected = false;
			}
		}
		for (int keyCode : new ArrayList<>(heldKeyCodeCounts.keySet())) {
			if (target != null) {
				target.postKeyReleased(keyCode);
			}
		}
		heldKeyCodeCounts.clear();
		keyPointerCounts.clear();
		associatedKeys.clear();
		capturedPointers.clear();
		joystickOwners.clear();
		joystickPointers.clear();
		editorPointerId = -1;
		editedIndex = -1;
		editingJoystickGroup = false;
		resizeEditing = false;
		if (overlayView != null) {
			overlayView.postInvalidate();
		}
	}

	private VirtualKey findKeyAt(float x, float y) {
		for (int i = 0; i < keypad.length; i++) {
			VirtualKey key = keypad[i];
			if (navigationMode == NAVIGATION_JOYSTICK && layoutEditMode == LAYOUT_EOF
					&& isNavigationKey(i)) {
				continue;
			}
			if (key.contains(x, y)) {
				return key;
			}
		}
		return null;
	}

	private void updateJoystickPointer(int pointer, float x, float y) {
		RectF bounds = getNavigationBounds();
		capturedPointers.add(pointer);
		if (!bounds.contains(x, y)) {
			releasePointerKey(pointer);
			return;
		}
		float radius = Math.max(1f, Math.min(bounds.width(), bounds.height()) * 0.5f);
		float dx = (x - bounds.centerX()) / radius;
		float dy = (y - bounds.centerY()) / radius;
		int direction = VirtualControlGeometry.directionFromDelta(dx, dy, JOYSTICK_DEAD_ZONE);
		if (direction == VirtualControlGeometry.CENTER) {
			releasePointerKey(pointer);
			joystickPointers.put(pointer, new PointF(bounds.centerX(), bounds.centerY()));
		} else {
			startPointerKey(pointer, keypad[NAV_KEY_IDS[direction]]);
			joystickPointers.put(pointer, new PointF(x, y));
		}
		if (overlayView != null) {
			overlayView.postInvalidate();
		}
	}

	@Override
	public boolean pointerPressed(int pointer, float x, float y) {
		if (disposed) {
			return false;
		}
		if (layoutEditMode == LAYOUT_EOF) {
			if (navigationMode == NAVIGATION_JOYSTICK && keypad[KEY_FIRE].contains(x, y)) {
				vibrate();
				return startPointerKey(pointer, keypad[KEY_FIRE]);
			}
			if (navigationMode == NAVIGATION_JOYSTICK && getNavigationBounds().contains(x, y)) {
				vibrate();
				joystickOwners.add(pointer);
				updateJoystickPointer(pointer, x, y);
				return true;
			}
			VirtualKey key = findKeyAt(x, y);
			if (key != null) {
				vibrate();
				return startPointerKey(pointer, key);
			}
			return false;
		}
		if (editorPointerId != -1 && editorPointerId != pointer) {
			capturedPointers.add(pointer);
			return true;
		}
		if (layoutEditMode == LAYOUT_CONTROL_EDITOR && navigationMode == NAVIGATION_JOYSTICK
				&& !keypad[KEY_FIRE].contains(x, y) && getNavigationBounds().contains(x, y)) {
			beginJoystickGroupEdit(pointer, x, y);
			return true;
		}
		if (layoutEditMode == LAYOUT_KEYS || layoutEditMode == LAYOUT_CONTROL_EDITOR) {
			if (layoutEditMode == LAYOUT_CONTROL_EDITOR && keypad[KEY_FIRE].contains(x, y)) {
				editedIndex = KEY_FIRE;
				editorPointerId = pointer;
				capturedPointers.add(pointer);
				RectF rect = keypad[KEY_FIRE].rect;
				resizeEditing = isResizeHandle(rect, x, y);
				if (resizeEditing) {
					offsetX = x;
					offsetY = y;
					prevScaleX = individualScaleX[KEY_FIRE];
					prevScaleY = individualScaleY[KEY_FIRE];
				} else {
					offsetX = x - rect.left;
					offsetY = y - rect.top;
				}
				keypad[KEY_FIRE].selected = true;
				if (overlayView != null) overlayView.postInvalidate();
				return true;
			}
			for (int i = 0; i < keypad.length; i++) {
				if (keypad[i].contains(x, y)) {
					editedIndex = i;
					editorPointerId = pointer;
					capturedPointers.add(pointer);
					RectF rect = keypad[i].rect;
					resizeEditing = layoutEditMode == LAYOUT_CONTROL_EDITOR && isResizeHandle(rect, x, y);
					if (resizeEditing) {
						offsetX = x;
						offsetY = y;
						prevScaleX = individualScaleX[i];
						prevScaleY = individualScaleY[i];
					} else {
						offsetX = x - rect.left;
						offsetY = y - rect.top;
					}
					keypad[i].selected = true;
					if (overlayView != null) {
						overlayView.postInvalidate();
					}
					return true;
				}
			}
			return false;
		}
		if (layoutEditMode == LAYOUT_SCALES) {
			int index = -1;
			for (int group = 0; group < keyScaleGroups.length && index < 0; group++) {
				for (int key : keyScaleGroups[group]) {
					if (keypad[key].contains(x, y)) {
						index = group;
						break;
					}
				}
			}
			if (editedIndex == index) {
				editedIndex = -1;
				editorPointerId = -1;
				highlightGroup(-1);
			} else if (index >= 0) {
				editedIndex = index;
				editorPointerId = pointer;
				capturedPointers.add(pointer);
				highlightGroup(index);
			}
			if (editedIndex >= 0) {
				prevScaleX = keyScales[editedIndex * 2];
				prevScaleY = keyScales[editedIndex * 2 + 1];
				offsetX = x;
				offsetY = y;
			}
			if (overlayView != null) {
				overlayView.postInvalidate();
			}
			return editedIndex >= 0;
		}
		return false;
	}

	private boolean isResizeHandle(RectF rect, float x, float y) {
		float handle = Math.max(18f, Math.min(rect.width(), rect.height()) * 0.18f);
		return x >= rect.right - handle && y >= rect.bottom - handle;
	}

	private void beginJoystickGroupEdit(int pointer, float x, float y) {
		editorPointerId = pointer;
		capturedPointers.add(pointer);
		editingJoystickGroup = true;
		editedIndex = NAV_KEY_IDS[0];
		joystickStartBounds = getNavigationBounds();
		resizeEditing = isResizeHandle(joystickStartBounds, x, y);
		offsetX = resizeEditing ? (x - joystickStartBounds.centerX()) : x;
		offsetY = resizeEditing ? (y - joystickStartBounds.centerY()) : y;
		for (int i = 0; i < NAV_DIRECTION_COUNT; i++) {
			int id = NAV_KEY_IDS[i];
			joystickStartRects[i] = new RectF(keypad[id].rect);
			joystickStartScaleX[i] = individualScaleX[id];
			joystickStartScaleY[i] = individualScaleY[id];
		}
		if (overlayView != null) {
			overlayView.postInvalidate();
		}
	}

	private int controlScaleGroup(int keyId) {
		for (int group = 0; group < keyScaleGroups.length; group++) {
			for (int item : keyScaleGroups[group]) {
				if (item == keyId) {
					return group;
				}
			}
		}
		return 0;
	}

	private void resizeIndividualControl(int keyId, float scaleX, float scaleY) {
		int group = controlScaleGroup(keyId);
		individualScaleX[keyId] = VirtualControlGeometry.clamp(scaleX, 0.25f, 3f);
		individualScaleY[keyId] = VirtualControlGeometry.clamp(scaleY, 0.25f, 3f);
		resizeKey(keyId, keySize * keyScales[group * 2] * individualScaleX[keyId],
				keySize * keyScales[group * 2 + 1] * individualScaleY[keyId]);
	}

	private void applyJoystickGroupEdit(float x, float y) {
		if (joystickStartBounds == null) return;
		if (!resizeEditing) {
			float dx = VirtualControlGeometry.clamp(x-offsetX, screen.left-joystickStartBounds.left,
					screen.right-joystickStartBounds.right);
			float dy = VirtualControlGeometry.clamp(y-offsetY, screen.top-joystickStartBounds.top,
					screen.bottom-joystickStartBounds.bottom);
			for (int i=0;i<NAV_DIRECTION_COUNT;i++) {
				int id=NAV_KEY_IDS[i];
				keypad[id].rect.set(joystickStartRects[i]);
				keypad[id].rect.offset(dx,dy);
				anchorKeyToScreen(id);
			}
		} else {
			float startRadius=(float)Math.hypot(offsetX,offsetY);
			float radius=(float)Math.hypot(x-joystickStartBounds.centerX(), y-joystickStartBounds.centerY());
			float min=0.25f, max=Math.min(3f, Math.min(screen.width()/joystickStartBounds.width(),
					screen.height()/joystickStartBounds.height()));
			for(int i=0;i<NAV_DIRECTION_COUNT;i++) {
				min=Math.max(min,Math.max(.25f/joystickStartScaleX[i],.25f/joystickStartScaleY[i]));
				max=Math.min(max,Math.min(3f/joystickStartScaleX[i],3f/joystickStartScaleY[i]));
			}
			float factor=VirtualControlGeometry.clamp(startRadius>1f?radius/startRadius:1f,min,Math.max(min,max));
			float width=joystickStartBounds.width()*factor,height=joystickStartBounds.height()*factor;
			float left=VirtualControlGeometry.clampPosition(joystickStartBounds.centerX()-width/2f,width,screen.left,screen.right);
			float top=VirtualControlGeometry.clampPosition(joystickStartBounds.centerY()-height/2f,height,screen.top,screen.bottom);
			for(int i=0;i<NAV_DIRECTION_COUNT;i++) {
				int id=NAV_KEY_IDS[i];RectF start=joystickStartRects[i];
				resizeIndividualControl(id,joystickStartScaleX[i]*factor,joystickStartScaleY[i]*factor);
				keypad[id].rect.offsetTo(left+(start.left-joystickStartBounds.left)*factor,
						top+(start.top-joystickStartBounds.top)*factor);
				anchorKeyToScreen(id);
			}
		}
		if(overlayView!=null) overlayView.postInvalidate();
	}

	private void applySingleControlEdit(float x, float y) {
		VirtualKey key = keypad[editedIndex];
		if (resizeEditing) {
			float dx = (x - offsetX) / Math.max(1f, keySize);
			float dy = (y - offsetY) / Math.max(1f, keySize);
			resizeIndividualControl(editedIndex, prevScaleX + dx, prevScaleY + dy);
			RectF rect = key.rect;
			float left = VirtualControlGeometry.clampPosition(rect.left, rect.width(), screen.left, screen.right);
			float top = VirtualControlGeometry.clampPosition(rect.top, rect.height(), screen.top, screen.bottom);
			rect.offsetTo(left, top);
			anchorKeyToScreen(editedIndex);
		} else if (layoutEditMode == LAYOUT_CONTROL_EDITOR) {
			RectF rect=key.rect;
			rect.offsetTo(VirtualControlGeometry.clampPosition(x-offsetX,rect.width(),screen.left,screen.right),
					VirtualControlGeometry.clampPosition(y-offsetY,rect.height(),screen.top,screen.bottom));
			anchorKeyToScreen(editedIndex);
		} else {
			RectF rect = key.rect;
			rect.offsetTo(x - offsetX, y - offsetY);
			key.snapMode = RectSnap.NO_SNAP;
			for (int i = 0; i < keypad.length; i++) {
				if (i != editedIndex && findSnap(editedIndex, i)) {
					break;
				}
			}
			if (key.snapMode == RectSnap.NO_SNAP) {
				key.snapMode = RectSnap.getSnap(rect, screen, key.snapOffset);
				key.snapOrigin = SCREEN;
				if (Math.abs(key.snapOffset.x) <= snapRadius) key.snapOffset.x = 0;
				if (Math.abs(key.snapOffset.y) <= snapRadius) key.snapOffset.y = 0;
			}
			snapKey(editedIndex, 0);
		}
		if (overlayView != null) {
			overlayView.postInvalidate();
		}
	}

	@Override
	public boolean pointerDragged(int pointer, float x, float y) {
		if (layoutEditMode == LAYOUT_EOF) {
			if (!capturedPointers.contains(pointer)) {
				return false;
			}
			if (joystickOwners.contains(pointer)) {
				if (!keypad[KEY_FIRE].contains(x, y) && getNavigationBounds().contains(x, y)) {
					updateJoystickPointer(pointer, x, y);
				} else {
					releasePointerKey(pointer);
					if (overlayView != null) overlayView.postInvalidate();
				}
			} else {
				VirtualKey key = findKeyAt(x, y);
				if (key != associatedKeys.get(pointer)) {
					startPointerKey(pointer, key);
					if (overlayView != null) overlayView.postInvalidate();
				}
			}
			return true;
		}
		if (pointer != editorPointerId || editedIndex < 0) {
			return capturedPointers.contains(pointer);
		}
		if (editingJoystickGroup) {
			applyJoystickGroupEdit(x, y);
			return true;
		}
		if (layoutEditMode == LAYOUT_KEYS || layoutEditMode == LAYOUT_CONTROL_EDITOR) {
			applySingleControlEdit(x, y);
			return true;
		}
		if (layoutEditMode == LAYOUT_SCALES) {
			float dx = x - offsetX;
			float dy = offsetY - y;
			int index = editedIndex * 2;
			float scaleX = VirtualControlGeometry.clamp(prevScaleX + dx / Math.min(screen.centerX(), screen.centerY()), 0.25f, 3f);
			float scaleY = VirtualControlGeometry.clamp(prevScaleY + dy / Math.min(screen.centerX(), screen.centerY()), 0.25f, 3f);
			if (Math.abs(1 - scaleX) <= SCALE_SNAP_RADIUS) scaleX = 1;
			if (Math.abs(1 - scaleY) <= SCALE_SNAP_RADIUS) scaleY = 1;
			keyScales[index] = scaleX;
			keyScales[index + 1] = scaleY;
			resizeKeyGroup(editedIndex);
			snapKeys();
			if (overlayView != null) overlayView.postInvalidate();
			return true;
		}
		return false;
	}

	@Override
	public boolean pointerReleased(int pointer, float x, float y) {
		boolean handled = capturedPointers.remove(pointer);
		joystickOwners.remove(pointer);
		if (layoutEditMode == LAYOUT_EOF) {
			releasePointerKey(pointer);
			if (overlayView != null) overlayView.postInvalidate();
			return handled;
		}
		if (pointer != editorPointerId) {
			return handled;
		}
		if (layoutEditMode == LAYOUT_KEYS || layoutEditMode == LAYOUT_CONTROL_EDITOR) {
			if (!editingJoystickGroup) {
				for (int key = 0; key < keypad.length; key++) {
					VirtualKey vKey = keypad[key];
					if (vKey.snapOrigin == editedIndex) {
						vKey.snapMode = RectSnap.NO_SNAP;
						for (int i = 0; i < KEYBOARD_SIZE; i++) {
							if (i != key && findSnap(key, i)) break;
						}
						if (vKey.snapMode == RectSnap.NO_SNAP) {
							vKey.snapMode = RectSnap.getSnap(vKey.rect, screen, vKey.snapOffset);
							vKey.snapOrigin = SCREEN;
							if (Math.abs(vKey.snapOffset.x) <= snapRadius) vKey.snapOffset.x = 0;
							if (Math.abs(vKey.snapOffset.y) <= snapRadius) vKey.snapOffset.y = 0;
						}
						snapKey(key, 0);
					}
				}
			}
			snapKeys();
			if (editedIndex >= 0) keypad[editedIndex].selected = false;
		} else if (layoutEditMode == LAYOUT_SCALES) {
			if (editedIndex >= 0) highlightGroup(-1);
		}
		editedIndex = -1;
		editorPointerId = -1;
		editingJoystickGroup = false;
		resizeEditing = false;
		joystickStartBounds = null;
		if (overlayView != null) overlayView.postInvalidate();
		return handled;
	}

	@Override
	public void show() {
		if (settings.vkHideDelay > 0 && obscuresVirtualScreen) {
			handler.removeCallbacks(this);
			if (!visible) {
				visible = true;
				overlayView.postInvalidate();
			}
		}
	}

	@Override
	public void hide() {
		long delay = settings.vkHideDelay;
		if (delay > 0 && obscuresVirtualScreen && layoutEditMode == LAYOUT_EOF) {
			handler.postDelayed(this, delay);
		}
	}

	@Override
	public void cancel() {
		releaseAllPointers(true);
	}

	@Override
	public void run() {
		if (disposed || !capturedPointers.isEmpty() || layoutEditMode != LAYOUT_EOF) return;
		visible = false;
		if (overlayView != null) overlayView.postInvalidate();
	}

	@Override
	public boolean keyPressed(int keyCode) {
		int hashCode = 31 * (31 + keyCode);
		for (VirtualKey key : keypad) {
			if (key.hashCode() == hashCode) {
				key.selected = true;
				overlayView.postInvalidate();
				break;
			}
		}
		return false;
	}

	@Override
	public boolean keyRepeated(int keyCode) {
		return false;
	}

	@Override
	public boolean keyReleased(int keyCode) {
		int hashCode = 31 * (31 + keyCode);
		for (VirtualKey key : keypad) {
			if (key.hashCode() == hashCode) {
				key.selected = false;
				overlayView.postInvalidate();
				break;
			}
		}
		return false;
	}

	private void vibrate() {
		if (settings.vkFeedback) ContextHolder.vibrateKey(FEEDBACK_DURATION);
	}

	public void setView(View view) {
		overlayView = view;
	}

	public int getKeyStatesVodafone() {
		int keyStates = 0;
		for (int i = 0; i < keypad.length; i++) {
			VirtualKey key = keypad[i];
			if (key.selected) {
				keyStates |= getKeyBit(i);
			}
		}
		return keyStates;
	}

	private int getKeyBit(int vKey) {
		return switch (vKey) {
			case KEY_NUM0       -> 1      ; //  0 0
			case KEY_NUM1       -> 1 <<  1; //  1 1
			case KEY_NUM2       -> 1 <<  2; //  2 2
			case KEY_NUM3       -> 1 <<  3; //  3 3
			case KEY_NUM4       -> 1 <<  4; //  4 4
			case KEY_NUM5       -> 1 <<  5; //  5 5
			case KEY_NUM6       -> 1 <<  6; //  6 6
			case KEY_NUM7       -> 1 <<  7; //  7 7
			case KEY_NUM8       -> 1 <<  8; //  8 8
			case KEY_NUM9       -> 1 <<  9; //  9 9
			case KEY_STAR       -> 1 << 10; // 10 *
			case KEY_POUND      -> 1 << 11; // 11 #
			case KEY_UP         -> 1 << 12; // 12 Up
			case KEY_LEFT       -> 1 << 13; // 13 Left
			case KEY_RIGHT      -> 1 << 14; // 14 Right
			case KEY_DOWN       -> 1 << 15; // 15 Down
			case KEY_FIRE       -> 1 << 16; // 16 Select
			case KEY_SOFT_LEFT  -> 1 << 17; // 17 Softkey 1
			case KEY_SOFT_RIGHT -> 1 << 18; // 18 Softkey 2
			// TODO: 05.08.2020 Softkey3 mapped to KEY_C
			case KEY_C          -> 1 << 19; // 19 Softkey 3
			case KEY_UP_RIGHT   -> 1 << 20; // 20 Upper Right
			case KEY_UP_LEFT    -> 1 << 21; // 21 Upper Left
			case KEY_DOWN_RIGHT -> 1 << 22; // 22 Lower Right
			case KEY_DOWN_LEFT  -> 1 << 23; // 23 Lower Left
			default             -> 0      ;
		};
	}

	public void saveScreenParams() {
		float scale = virtualScreen.width() / screen.width();
		settings.screenScaleRatio = Math.round(scale * 100);
		settings.screenGravity = 1;
		ProfilesManager.saveConfig(settings);
	}

	private class VirtualKey implements Runnable {
		final String label;
		final int keyCode;
		final RectF rect = new RectF();
		final PointF snapOffset = new PointF();
		int snapOrigin;
		int snapMode;
		boolean snapValid;
		boolean selected;
		boolean visible = true;
		boolean opaque = true;
		int corners;
		private final int hashCode;
		private int repeatCount;

		VirtualKey(int keyCode, String label) {
			this.keyCode = keyCode;
			this.label = label;
			hashCode = 31 * (31 + this.keyCode);
		}

		void resize(float width, float height) {
			rect.right = rect.left + width;
			rect.bottom = rect.top + height;
		}

		boolean contains(float x, float y) {
			return visible && rect.contains(x, y);
		}

		void paint(CanvasWrapper g) {
			int bgColor;
			int fgColor;
			if (selected) {
				bgColor = settings.vkBgColorSelected;
				fgColor = settings.vkFgColorSelected;
			} else {
				bgColor = settings.vkBgColor;
				fgColor = settings.vkFgColor;
			}
			int alpha = ((opaque && settings.vkForceOpacity) || layoutEditMode != LAYOUT_EOF ? 0xFF : settings.vkAlpha) << 24;
			g.setFillColor((layoutEditMode != LAYOUT_EOF ? (0xFF / 3) << 24 : alpha) | bgColor);
			g.setTextColor(alpha | fgColor);
			g.setDrawColor(alpha | settings.vkOutlineColor);

			switch (settings.vkButtonShape) {
				case SHAPE_ROUND_RECT -> {
					g.fillRoundRect(rect, corners, corners);
					g.drawRoundRect(rect, corners, corners);
				}
				case SHAPE_RECT -> {
					g.fillRect(rect);
					g.drawRect(rect);
				}
				case SHAPE_OVAL -> {
					g.fillArc(rect, 0, 360);
					g.drawArc(rect, 0, 360);
				}
			}
			g.drawString(label, rect.centerX(), rect.centerY());
		}

		@NonNull
		public String toString() {
			return "[" + label + ": " + rect.left + ", " + rect.top + ", " + rect.right + ", " + rect.bottom + "]";
		}

		public int hashCode() {
			return hashCode;
		}

		@Override
		public void run() {
			if (target == null) {
				selected = false;
				repeatCount = 0;
				return;
			}
			if (selected) {
				onRepeat();
			} else {
				repeatCount = 0;
			}
		}

		public void onRepeat() {
			handler.postDelayed(this, repeatCount > 6 ? 80 : REPEAT_INTERVALS[repeatCount++]);
			target.postKeyRepeated(keyCode);
		}

		protected void onDown() {
			selected = true;
			pressKeyCode(keyCode);
			handler.postDelayed(this, 400);
		}

		public void onUp() {
			selected = false;
			handler.removeCallbacks(this);
			releaseKeyCode(keyCode);
		}
	}

	private class DualKey extends VirtualKey {

		final int secondKeyCode;
		private final int hashCode;

		DualKey(int keyCode, int secondKeyCode, String label) {
			super(keyCode, label);
			if (secondKeyCode == 0) throw new IllegalArgumentException();
			this.secondKeyCode = secondKeyCode;
			hashCode = 31 * (31 + this.keyCode) + this.secondKeyCode;
		}

		@Override
		protected void onDown() {
			super.onDown();
			pressKeyCode(secondKeyCode);
		}

		@Override
		public void onUp() {
			super.onUp();
			releaseKeyCode(secondKeyCode);
		}

		@Override
		public void onRepeat() {
			super.onRepeat();
			target.postKeyRepeated(secondKeyCode);
		}

		@Override
		public int hashCode() {
			return hashCode;
		}
	}

	private class MenuKey extends VirtualKey {

		MenuKey() {
			super(KeyMapper.KEY_OPTIONS_MENU, "M");
		}

		@Override
		protected void onDown() {
			selected = true;
			handler.postDelayed(this, 500);
		}

		@Override
		public void onUp() {
			if (selected) {
				selected = false;
				handler.removeCallbacks(this);
				MicroActivity activity = ContextHolder.getActivity();
				if (activity != null) {
					activity.openOptionsMenu();
				}
			}
		}

		@Override
		public void run() {
			selected = false;
			MicroActivity activity = ContextHolder.getActivity();
			if (activity != null) {
				activity.runOnUiThread(activity::showExitConfirmation);
			}
		}
	}
}
