/*
 * Copyright 2012 Kulikov Dmitriy
 * Copyright 2017-2018 Nikita Shakarun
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

package com.github.eka2l1.emu.overlay;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.appcompat.content.res.AppCompatResources;
import com.github.eka2l1.R;

import com.github.eka2l1.emu.Emulator;
import com.github.eka2l1.emu.Keycode;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;


public class VirtualKeyboard implements Overlay, Runnable {

    private static final String TAG = VirtualKeyboard.class.getName();
    private static final String ARROW_LEFT = "\u2190";
    private static final String ARROW_UP = "\u2191";
    private static final String ARROW_RIGHT = "\u2192";
    private static final String ARROW_DOWN = "\u2193";
    private static final String ARROW_UP_LEFT = "\u2196";
    private static final String ARROW_UP_RIGHT = "\u2197";
    private static final String ARROW_DOWN_LEFT = "\u2199";
    private static final String ARROW_DOWN_RIGHT = "\u2198";

    public interface LayoutListener {
        void layoutChanged(VirtualKeyboard vk);
    }

    protected class VirtualKey {

        private RectF rect;
        private int keyCode, secondKeyCode;
        private final String label;
        private boolean selected;
        private boolean visible;
        private int corners = 0;
        private Drawable icon;
        private int iconColor;

        VirtualKey(int keyCode, String label) {
            this.keyCode = keyCode;
            this.label = label;
            this.visible = true;
            rect = new RectF();
        }

        VirtualKey(int keyCode, int secondKeyCode, String label) {
            this(keyCode, label);
            this.secondKeyCode = secondKeyCode;
        }

        // Drawn in place of the label, which still names the key in the settings.
        void setIcon(Drawable icon, int color) {
            this.icon = icon == null ? null : icon.mutate();
            this.iconColor = color;
        }

        int getKeyCode() {
            return keyCode;
        }

        int getSecondKeyCode() {
            return secondKeyCode;
        }

        void setSelected(boolean flag) {
            selected = flag;
        }

        public void setVisible(boolean flag) {
            visible = flag;
        }

        public boolean isVisible() {
            return visible;
        }

        public RectF getRect() {
            return rect;
        }

        void resize(float width, float height) {
            rect.right = rect.left + width;
            rect.bottom = rect.top + height;
        }

        public boolean contains(float x, float y) {
            return visible && rect.contains(x, y);
        }

        public void paint(Canvas g) {
            int bgColor;
            int fgColor;
            if (selected) {
                bgColor = colors[BACKGROUND_SELECTED];
                fgColor = colors[FOREGROUND_SELECTED];
            } else {
                bgColor = colors[BACKGROUND];
                fgColor = colors[FOREGROUND];
            }
            int olColor = colors[OUTLINE];
            fillPaint.setColor(bgColor);
            textPaint.setColor(fgColor);
            drawPaint.setColor(olColor);

            switch (shape) {
                case ROUND_RECT_SHAPE:
                    g.drawRoundRect(rect, corners, corners, fillPaint);
                    g.drawRoundRect(rect, corners, corners, drawPaint);
                    break;
                case RECT_SHAPE:
                    g.drawRect(rect, fillPaint);
                    g.drawRect(rect, drawPaint);
                    break;
                case OVAL_SHAPE:
                    g.drawArc(rect, 0, 360, false, fillPaint);
                    g.drawArc(rect, 0, 360, false, drawPaint);
                    break;
            }
            if (icon != null) {
                int half = (int) (Math.min(rect.width(), rect.height()) * 0.3f);
                int cx = (int) rect.centerX();
                int cy = (int) rect.centerY();
                icon.setBounds(cx - half, cy - half, cx + half, cy + half);
                icon.setTint(iconColor == 0 ? fgColor : (fgColor & 0xFF000000) | (iconColor & 0x00FFFFFF));
                icon.draw(g);
            } else {
                g.drawText(label, rect.centerX(), rect.centerY() - textCenterOffset, textPaint);
            }
        }

        public String getLabel() {
            return label;
        }

        @NonNull
        public String toString() {
            return "[" + label + ": " + rect.left + ", " + rect.top + ", " + rect.right + ", " + rect.bottom + "]";
        }

        public int hashCode() {
            final int prime = 31;
            int result = 1;
            result = prime * result + keyCode;
            result = prime * result + secondKeyCode;
            return result;
        }
    }

    private static final int KEYBOARD_SIZE = 55;
    static final int SCREEN = -1;

    static final int KEY_NUM1 = 0;
    static final int KEY_NUM2 = 1;
    static final int KEY_NUM3 = 2;
    static final int KEY_NUM4 = 3;
    static final int KEY_NUM5 = 4;
    static final int KEY_NUM6 = 5;
    static final int KEY_NUM7 = 6;
    static final int KEY_NUM8 = 7;
    static final int KEY_NUM9 = 8;
    static final int KEY_NUM0 = 9;
    static final int KEY_STAR = 10;
    static final int KEY_POUND = 11;
    static final int KEY_SOFT_LEFT = 12;
    static final int KEY_SOFT_RIGHT = 13;
    static final int KEY_DIAL = 14;
    static final int KEY_CANCEL = 15;
    static final int KEY_UP_LEFT = 16;
    static final int KEY_UP = 17;
    static final int KEY_UP_RIGHT = 18;
    static final int KEY_LEFT = 19;
    static final int KEY_RIGHT = 20;
    static final int KEY_DOWN_LEFT = 21;
    static final int KEY_DOWN = 22;
    static final int KEY_DOWN_RIGHT = 23;
    static final int KEY_FIRE = 24;
    static final int KEY_CALL = 25;
    static final int KEY_END = 26;
    static final int KEY_EDIT = 27;
    static final int KEY_A = 28;
    static final int KEY_SPACE = KEY_A + 26;

    // Keys from here on are the letter keys, listed apart from the phone keys.
    private static final int LETTER_KEYS_START = KEY_A;
    private static final String[] LETTER_ROWS = {"QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM"};
    private static final int SPACE_KEY_COLUMNS = 4;

    private static final int LAYOUT_SIGNATURE = 0x564B4C00;
    private static final int LAYOUT_OLD_VERSION = 1;
    private static final int LAYOUT_VERSION = 2;
    // Optional extension block. Older layout readers skip unknown blocks by length.
    private static final int LAYOUT_CONTROL_SETTINGS = 3;

    private static final float JOYSTICK_DEAD_ZONE = 0.18f;
    private static final int NAV_DIRECTION_COUNT = 8;
    private static final int[] NAV_KEY_IDS = {
            KEY_UP, KEY_UP_RIGHT, KEY_RIGHT, KEY_DOWN_RIGHT,
            KEY_DOWN, KEY_DOWN_LEFT, KEY_LEFT, KEY_UP_LEFT
    };

    public static final int NAVIGATION_DPAD = 0;
    public static final int NAVIGATION_JOYSTICK = 1;
    public static final int LAYOUT_CONTROL_EDITOR = 3;

    private static final int NUM_VARIANTS = 4;

    public static final int LAYOUT_EOF = -1;
    public static final int LAYOUT_KEYS = 0;
    public static final int LAYOUT_SCALES = 1;
    public static final int LAYOUT_COLORS = 2;

    private int delay = -1;
    protected int shape;

    public static final int CUSTOMIZABLE_TYPE = 0;
    public static final int PHONE_DIGITS_TYPE = 1;
    public static final int PHONE_ARROWS_TYPE = 2;

    public static final int OVAL_SHAPE = 0;
    public static final int RECT_SHAPE = 1;
    public static final int ROUND_RECT_SHAPE = 2;

    public static final int BACKGROUND = 0;
    public static final int FOREGROUND = 1;
    public static final int BACKGROUND_SELECTED = 2;
    public static final int FOREGROUND_SELECTED = 3;
    public static final int OUTLINE = 4;

    private int[] colors = {
            0x40D0D0D0,
            0x40000080,
            0x40000080,
            0x40FFFFFF,
            0x40FFFFFF
    };

    private static final int SCALE_JOYSTICK = 0;
    private static final int SCALE_SOFT_KEYS = 1;
    private static final int SCALE_DIAL_KEYS = 2;
    private static final int SCALE_DIGITS = 3;
    private static final int SCALE_FIRE_KEY = 4;
    private static final int SCALE_LETTERS = 5;

    private static final float SCALE_SNAP_RADIUS = 0.05f;

    private float[] keyScales = {
            1,
            1,
            1,
            0.75f,
            1.5f,
            0.6f
    };

    private int[][] keyScaleGroups = {
            {
                    KEY_UP_LEFT,
                    KEY_UP,
                    KEY_UP_RIGHT,
                    KEY_LEFT,
                    KEY_RIGHT,
                    KEY_DOWN_LEFT,
                    KEY_DOWN,
                    KEY_DOWN_RIGHT
            },
            {
                    KEY_SOFT_LEFT,
                    KEY_SOFT_RIGHT
            },
            {
                    KEY_DIAL,
                    KEY_CANCEL,
                    KEY_CALL,
                    KEY_END,
                    KEY_EDIT,
            },
            {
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
            },
            {
                    KEY_FIRE
            },
            new int[KEYBOARD_SIZE - LETTER_KEYS_START]
    };

    private View overlayView;
    private boolean landscape;
    private boolean obscuresVirtualScreen;
    private boolean feedback;
    private int navigationMode = NAVIGATION_DPAD;
    private static final int FEEDBACK_DURATION = 50;

    private boolean visible, hiding, skip;
    private volatile boolean disposed;
    private final Object waiter = new Object();
    private Thread hider;

    private int[] snapOrigins;
    private int[] snapModes;
    private PointF[] snapOffsets;
    protected boolean[] snapValid;
    private int[] snapStack;

    private int layoutEditMode;
    private int editedIndex = -1;
    private int editorPointerId = -1;
    private boolean editingJoystickGroup;
    private RectF joystickEditStartBounds;
    private final RectF[] joystickEditStartRects = new RectF[NAV_DIRECTION_COUNT];
    private final float[] joystickEditStartScales = new float[NAV_DIRECTION_COUNT];
    private boolean resizeEditing;
    private float offsetX, offsetY;
    private float prevScale;

    protected RectF screen;
    protected RectF virtualScreen;
    private float keySize;
    private float minimumKeySize;
    private float minControlSize;
    private float snapRadius;

    protected VirtualKey[] keypad;
    private final Map<Integer, VirtualKey> associatedKeys = new HashMap<>();
    private final Map<Integer, PointF> joystickPointers = new HashMap<>();
    private final Map<Integer, Integer> heldScanCounts = new HashMap<>();
    private final Set<Integer> capturedPointers = new HashSet<>();
    private final float[] individualKeyScales = new float[KEYBOARD_SIZE];

    protected LayoutListener listener;

    private Paint drawPaint = new Paint();
    private Paint fillPaint = new Paint();
    private Paint textPaint = new Paint();
    private Paint navigationPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Paint navigationOutlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Paint editorHintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Paint editorHintTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float textCenterOffset;

    public VirtualKeyboard(Context context) {
        this(context, 1);
    }

    public VirtualKeyboard(Context context, int variant) {
        shape = ROUND_RECT_SHAPE;
        keypad = new VirtualKey[KEYBOARD_SIZE];
        for (int i = 0; i < individualKeyScales.length; i++) {
            individualKeyScales[i] = 1f;
        }
        landscape = context.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;

        for (int i = KEY_NUM1; i < 9; i++) {
            keypad[i] = new VirtualKey(Keycode.KEY_NUM1 + i, Integer.toString(1 + i));
        }

        keypad[KEY_NUM0] = new VirtualKey(Keycode.KEY_NUM0, "0");
        keypad[KEY_STAR] = new VirtualKey(Keycode.KEY_STAR, "*");
        keypad[KEY_POUND] = new VirtualKey(Keycode.KEY_POUND, "#");

        // The phone keys carry symbols, which leaves every letter to the letter keys.
        keypad[KEY_SOFT_LEFT] = new VirtualKey(Keycode.KEY_SOFT_LEFT, context.getString(R.string.virtual_key_soft_left));
        keypad[KEY_SOFT_LEFT].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_soft_left), 0);
        keypad[KEY_SOFT_RIGHT] = new VirtualKey(Keycode.KEY_SOFT_RIGHT, context.getString(R.string.virtual_key_soft_right));
        keypad[KEY_SOFT_RIGHT].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_soft_right), 0);

        // Retired, never shown. It keeps its slot because saved layouts name snap origins by index.
        keypad[KEY_DIAL] = new VirtualKey(Keycode.KEY_SEND, "");
        keypad[KEY_DIAL].setVisible(false);
        keypad[KEY_CANCEL] = new VirtualKey(Keycode.KEY_CLEAR, context.getString(R.string.virtual_key_clear));
        keypad[KEY_CANCEL].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_clear), 0);

        keypad[KEY_UP_LEFT] = new VirtualKey(Keycode.KEY_UP, Keycode.KEY_LEFT, ARROW_UP_LEFT);
        keypad[KEY_UP] = new VirtualKey(Keycode.KEY_UP, ARROW_UP);
        keypad[KEY_UP_RIGHT] = new VirtualKey(Keycode.KEY_UP, Keycode.KEY_RIGHT, ARROW_UP_RIGHT);

        keypad[KEY_LEFT] = new VirtualKey(Keycode.KEY_LEFT, ARROW_LEFT);
        keypad[KEY_RIGHT] = new VirtualKey(Keycode.KEY_RIGHT, ARROW_RIGHT);

        keypad[KEY_DOWN_LEFT] = new VirtualKey(Keycode.KEY_DOWN, Keycode.KEY_LEFT, ARROW_DOWN_LEFT);
        keypad[KEY_DOWN] = new VirtualKey(Keycode.KEY_DOWN, ARROW_DOWN);
        keypad[KEY_DOWN_RIGHT] = new VirtualKey(Keycode.KEY_DOWN, Keycode.KEY_RIGHT, ARROW_DOWN_RIGHT);

        keypad[KEY_FIRE] = new VirtualKey(Keycode.KEY_FIRE, context.getString(R.string.virtual_key_ok));
        keypad[KEY_FIRE].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_ok), 0);

        keypad[KEY_CALL] = new VirtualKey(Keycode.KEY_CALL, "Call");
        keypad[KEY_CALL].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_call), 0x34C759);
        keypad[KEY_END] = new VirtualKey(Keycode.KEY_END, "End");
        keypad[KEY_END].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_call_end), 0xFF3B30);
        keypad[KEY_EDIT] = new VirtualKey(Keycode.KEY_EDIT, context.getString(R.string.virtual_key_edit));
        keypad[KEY_EDIT].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_edit), 0);

        for (int i = 0; i < 26; i++) {
            keypad[KEY_A + i] = new VirtualKey(Keycode.KEY_A + i, String.valueOf((char) ('A' + i)));
        }
        keypad[KEY_SPACE] = new VirtualKey(Keycode.KEY_SPACE, context.getString(R.string.virtual_key_space));
        keypad[KEY_SPACE].setIcon(AppCompatResources.getDrawable(context, R.drawable.ic_vk_space), 0);
        for (int i = LETTER_KEYS_START; i < KEYBOARD_SIZE; i++) {
            keyScaleGroups[SCALE_LETTERS][i - LETTER_KEYS_START] = i;
        }

        snapOrigins = new int[keypad.length];
        snapModes = new int[keypad.length];
        snapOffsets = new PointF[keypad.length];
        snapValid = new boolean[keypad.length];
        snapStack = new int[keypad.length];

        drawPaint.setStyle(Paint.Style.STROKE);
        fillPaint.setStyle(Paint.Style.FILL);
        navigationPaint.setStyle(Paint.Style.FILL);
        navigationOutlinePaint.setStyle(Paint.Style.STROKE);
        navigationOutlinePaint.setStrokeWidth(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 2, context.getResources().getDisplayMetrics()));
        editorHintPaint.setColor(0xD0202830);
        editorHintPaint.setTextAlign(Paint.Align.CENTER);
        editorHintPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 14, context.getResources().getDisplayMetrics()));
        editorHintTextPaint.setColor(0xFFFFFFFF);
        editorHintTextPaint.setTextAlign(Paint.Align.CENTER);
        editorHintTextPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 14, context.getResources().getDisplayMetrics()));
        Resources res = context.getResources();
        minControlSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 24,
                res.getDisplayMetrics());
        Typeface typeface = Typeface.createFromAsset(res.getAssets(), "Roboto-Regular.ttf");
        textPaint.setTypeface(typeface);
        editorHintPaint.setTypeface(typeface);
        editorHintTextPaint.setTypeface(typeface);
        float size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 22, res.getDisplayMetrics());
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(size);
        float ascent = textPaint.ascent();
        float descent = textPaint.descent();
        textCenterOffset = (descent + ascent) / 2;

        resetLayout(variant);
        layoutEditMode = LAYOUT_EOF;
        visible = true;
        hider = new Thread(this, "MIDletVirtualKeyboard");
        hider.start();
    }

    protected void resetLayout(int variant) {
        switch (variant) {
            case 0:
                keyScales[SCALE_JOYSTICK] = 1;
                keyScales[SCALE_SOFT_KEYS] = 1;
                keyScales[SCALE_DIAL_KEYS] = 1;
                keyScales[SCALE_DIGITS] = 1;
                keyScales[SCALE_FIRE_KEY] = 1;

                setSnap(KEY_DOWN_RIGHT, SCREEN, RectSnap.INT_SOUTHEAST);
                setSnap(KEY_DOWN, KEY_DOWN_RIGHT, RectSnap.EXT_WEST);
                setSnap(KEY_DOWN_LEFT, KEY_DOWN, RectSnap.EXT_WEST);
                setSnap(KEY_LEFT, KEY_DOWN_LEFT, RectSnap.EXT_NORTH);
                setSnap(KEY_RIGHT, KEY_DOWN_RIGHT, RectSnap.EXT_NORTH);
                setSnap(KEY_UP_RIGHT, KEY_RIGHT, RectSnap.EXT_NORTH);
                setSnap(KEY_UP, KEY_UP_RIGHT, RectSnap.EXT_WEST);
                setSnap(KEY_UP_LEFT, KEY_UP, RectSnap.EXT_WEST);
                setSnap(KEY_FIRE, KEY_DOWN_RIGHT, RectSnap.EXT_NORTHWEST);
                setSnap(KEY_SOFT_LEFT, KEY_UP_LEFT, RectSnap.EXT_NORTH);
                setSnap(KEY_SOFT_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_NORTH);

                setSnap(KEY_STAR, SCREEN, RectSnap.INT_SOUTHWEST);
                setSnap(KEY_NUM0, KEY_STAR, RectSnap.EXT_EAST);
                setSnap(KEY_POUND, KEY_NUM0, RectSnap.EXT_EAST);
                setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM8, KEY_NUM7, RectSnap.EXT_EAST);
                setSnap(KEY_NUM9, KEY_NUM8, RectSnap.EXT_EAST);
                setSnap(KEY_NUM4, KEY_NUM7, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM5, KEY_NUM4, RectSnap.EXT_EAST);
                setSnap(KEY_NUM6, KEY_NUM5, RectSnap.EXT_EAST);
                setSnap(KEY_NUM1, KEY_NUM4, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM2, KEY_NUM1, RectSnap.EXT_EAST);
                setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST);
                setSnap(KEY_DIAL, KEY_NUM1, RectSnap.EXT_NORTH);
                setSnap(KEY_CANCEL, KEY_NUM3, RectSnap.EXT_NORTH);

                for (int i = KEY_NUM1; i < KEYBOARD_SIZE; i++) {
                    keypad[i].setVisible(true);
                }
                keypad[KEY_DIAL].setVisible(false);
                keypad[KEY_CANCEL].setVisible(false);
                resetOptionalKeys();
                break;
            case 1:
                keyScales[SCALE_JOYSTICK] = 1;
                keyScales[SCALE_SOFT_KEYS] = 1;
                keyScales[SCALE_DIAL_KEYS] = 1;
                keyScales[SCALE_DIGITS] = 1;
                keyScales[SCALE_FIRE_KEY] = 1;

                setSnap(KEY_DOWN_LEFT, SCREEN, RectSnap.INT_SOUTHWEST);
                setSnap(KEY_DOWN, KEY_DOWN_LEFT, RectSnap.EXT_EAST);
                setSnap(KEY_DOWN_RIGHT, KEY_DOWN, RectSnap.EXT_EAST);
                setSnap(KEY_LEFT, KEY_DOWN_LEFT, RectSnap.EXT_NORTH);
                setSnap(KEY_RIGHT, KEY_DOWN_RIGHT, RectSnap.EXT_NORTH);
                setSnap(KEY_UP_RIGHT, KEY_RIGHT, RectSnap.EXT_NORTH);
                setSnap(KEY_UP, KEY_UP_RIGHT, RectSnap.EXT_WEST);
                setSnap(KEY_UP_LEFT, KEY_UP, RectSnap.EXT_WEST);
                setSnap(KEY_FIRE, KEY_DOWN_RIGHT, RectSnap.EXT_NORTHWEST);
                setSnap(KEY_SOFT_LEFT, KEY_UP_LEFT, RectSnap.EXT_NORTH);
                setSnap(KEY_SOFT_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_NORTH);

                setSnap(KEY_POUND, SCREEN, RectSnap.INT_SOUTHEAST);
                setSnap(KEY_NUM0, KEY_POUND, RectSnap.EXT_WEST);
                setSnap(KEY_STAR, KEY_NUM0, RectSnap.EXT_WEST);
                setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM8, KEY_NUM7, RectSnap.EXT_EAST);
                setSnap(KEY_NUM9, KEY_NUM8, RectSnap.EXT_EAST);
                setSnap(KEY_NUM4, KEY_NUM7, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM5, KEY_NUM4, RectSnap.EXT_EAST);
                setSnap(KEY_NUM6, KEY_NUM5, RectSnap.EXT_EAST);
                setSnap(KEY_NUM1, KEY_NUM4, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM2, KEY_NUM1, RectSnap.EXT_EAST);
                setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST);
                setSnap(KEY_DIAL, KEY_NUM1, RectSnap.EXT_NORTH);
                setSnap(KEY_CANCEL, KEY_NUM3, RectSnap.EXT_NORTH);

                for (int i = KEY_NUM1; i < KEYBOARD_SIZE; i++) {
                    keypad[i].setVisible(true);
                }
                keypad[KEY_DIAL].setVisible(false);
                keypad[KEY_CANCEL].setVisible(false);
                resetOptionalKeys();
                break;
            case 2:
                keyScales[SCALE_JOYSTICK] = 1;
                keyScales[SCALE_SOFT_KEYS] = 1;
                keyScales[SCALE_DIAL_KEYS] = 1;
                keyScales[SCALE_DIGITS] = 1;
                keyScales[SCALE_FIRE_KEY] = 1;

                setSnap(KEY_DOWN, SCREEN, RectSnap.INT_SOUTH);
                setSnap(KEY_DOWN_RIGHT, KEY_DOWN, RectSnap.EXT_EAST);
                setSnap(KEY_DOWN_LEFT, KEY_DOWN, RectSnap.EXT_WEST);
                setSnap(KEY_LEFT, KEY_DOWN_LEFT, RectSnap.EXT_NORTH);
                setSnap(KEY_RIGHT, KEY_DOWN_RIGHT, RectSnap.EXT_NORTH);
                setSnap(KEY_UP_RIGHT, KEY_RIGHT, RectSnap.EXT_NORTH);
                setSnap(KEY_UP, KEY_UP_RIGHT, RectSnap.EXT_WEST);
                setSnap(KEY_UP_LEFT, KEY_UP, RectSnap.EXT_WEST);
                setSnap(KEY_FIRE, KEY_DOWN_RIGHT, RectSnap.EXT_NORTHWEST);
                setSnap(KEY_SOFT_LEFT, KEY_UP_LEFT, RectSnap.EXT_WEST);
                setSnap(KEY_SOFT_RIGHT, KEY_UP_RIGHT, RectSnap.EXT_EAST);

                for (int i = KEY_NUM1; i < KEY_SOFT_LEFT; i++) {
                    keypad[i].setVisible(false);
                }
                for (int i = KEY_SOFT_LEFT; i < KEYBOARD_SIZE; i++) {
                    keypad[i].setVisible(true);
                }
                keypad[KEY_DIAL].setVisible(false);
                keypad[KEY_CANCEL].setVisible(false);
                resetOptionalKeys();
                break;
            case 3:
                keyScales[SCALE_JOYSTICK] = 1;
                keyScales[SCALE_SOFT_KEYS] = 1;
                keyScales[SCALE_DIAL_KEYS] = 1;
                keyScales[SCALE_DIGITS] = 1;
                keyScales[SCALE_FIRE_KEY] = 1;

                setSnap(KEY_SOFT_LEFT, KEY_NUM1, RectSnap.EXT_WEST);
                setSnap(KEY_SOFT_RIGHT, KEY_NUM3, RectSnap.EXT_EAST);

                setSnap(KEY_STAR, KEY_NUM0, RectSnap.EXT_WEST);
                setSnap(KEY_NUM0, SCREEN, RectSnap.INT_SOUTH);
                setSnap(KEY_POUND, KEY_NUM0, RectSnap.EXT_EAST);
                setSnap(KEY_NUM7, KEY_STAR, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM8, KEY_NUM7, RectSnap.EXT_EAST);
                setSnap(KEY_NUM9, KEY_NUM8, RectSnap.EXT_EAST);
                setSnap(KEY_NUM4, KEY_NUM7, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM5, KEY_NUM4, RectSnap.EXT_EAST);
                setSnap(KEY_NUM6, KEY_NUM5, RectSnap.EXT_EAST);
                setSnap(KEY_NUM1, KEY_NUM4, RectSnap.EXT_NORTH);
                setSnap(KEY_NUM2, KEY_NUM1, RectSnap.EXT_EAST);
                setSnap(KEY_NUM3, KEY_NUM2, RectSnap.EXT_EAST);

                for (int i = KEY_NUM1; i < KEY_DIAL; i++) {
                    keypad[i].setVisible(true);
                }
                for (int i = KEY_DIAL; i < KEYBOARD_SIZE; i++) {
                    keypad[i].setVisible(false);
                }
                resetOptionalKeys();
                break;
        }
    }

    protected void resetOptionalKeys() {
        setSnap(KEY_CALL, KEY_SOFT_LEFT, RectSnap.EXT_NORTH);
        setSnap(KEY_END, KEY_SOFT_RIGHT, RectSnap.EXT_NORTH);
        keypad[KEY_CALL].setVisible(false);
        keypad[KEY_END].setVisible(false);
        setSnap(KEY_EDIT, KEY_CALL, RectSnap.EXT_NORTH);
        keypad[KEY_EDIT].setVisible(false);
        resetLetterKeys();
    }

    private static int letterKey(char letter) {
        return KEY_A + letter - 'A';
    }

    // A QWERTY block with every key switched off. It hangs from the middle of the left edge
    // in portrait and from the top centre in landscape, where the phone keys fill both sides.
    protected void resetLetterKeys() {
        keyScales[SCALE_LETTERS] = 0.6f;
        int anchor = landscape ? LETTER_ROWS[0].length() / 2 : 0;
        for (int row = 0; row < LETTER_ROWS.length; row++) {
            String letters = LETTER_ROWS[row];
            int first = row == 0 ? anchor : 0;
            if (row == 0) {
                setSnap(letterKey(letters.charAt(first)), SCREEN, landscape ? RectSnap.INT_NORTH : RectSnap.INT_WEST);
            } else {
                // The third row starts under S, which centres it under the second.
                setSnap(letterKey(letters.charAt(0)), letterKey(LETTER_ROWS[row - 1].charAt(row - 1)), RectSnap.EXT_SOUTH);
            }
            for (int i = first - 1; i >= 0; i--) {
                setSnap(letterKey(letters.charAt(i)), letterKey(letters.charAt(i + 1)), RectSnap.EXT_WEST);
            }
            for (int i = first + 1; i < letters.length(); i++) {
                setSnap(letterKey(letters.charAt(i)), letterKey(letters.charAt(i - 1)), RectSnap.EXT_EAST);
            }
        }
        setSnap(KEY_SPACE, letterKey('V'), RectSnap.EXT_SOUTH);
        for (int i = LETTER_KEYS_START; i < KEYBOARD_SIZE; i++) {
            keypad[i].setVisible(false);
        }
    }

    protected int getLayoutNum() {
        return NUM_VARIANTS;
    }

    public String[] getLayoutNames() {
        int num = getLayoutNum();
        String[] names = new String[num];
        for (int i = 0; i < num; i++) {
            names[i] = String.valueOf(i + 1);
        }
        return names;
    }

    public void setLayout(int layoutVariant) {
        releaseKeys();
        resetLayout(layoutVariant);
        for (int group = 0; group < keyScaleGroups.length; group++) {
            resizeKeyGroup(group);
        }
        snapKeys();
        repaint();
        notifyLayoutChanged();
    }

    public void writeLayout(DataOutputStream dos) throws IOException {
        dos.writeInt(LAYOUT_SIGNATURE);
        dos.writeInt(LAYOUT_VERSION);
        dos.writeInt(LAYOUT_KEYS);
        dos.writeInt(keypad.length * 20 + 4);
        dos.writeInt(keypad.length);
        for (int i = 0; i < keypad.length; i++) {
            dos.writeInt(keypad[i].hashCode());
            dos.writeBoolean(keypad[i].isVisible());
            dos.writeInt(snapOrigins[i]);
            dos.writeInt(snapModes[i]);
            dos.writeFloat(snapOffsets[i].x);
            dos.writeFloat(snapOffsets[i].y);
        }
        dos.writeInt(LAYOUT_SCALES);
        dos.writeInt(keyScales.length * 4 + 4);
        dos.writeInt(keyScales.length);
        for (float keyScale : keyScales) {
            dos.writeFloat(keyScale);
        }
        dos.writeInt(LAYOUT_COLORS);
        dos.writeInt(colors.length * 4 + 4);
        dos.writeInt(colors.length);
        for (int color : colors) {
            dos.writeInt(color);
        }
        dos.writeInt(LAYOUT_CONTROL_SETTINGS);
        dos.writeInt(individualKeyScales.length * 4 + 8);
        dos.writeInt(individualKeyScales.length);
        for (float scale : individualKeyScales) {
            dos.writeFloat(scale);
        }
        dos.writeInt(navigationMode);
        dos.writeInt(LAYOUT_EOF);
        dos.writeInt(0);
    }

    public void readLayout(DataInputStream dis) throws IOException {
        if (dis.readInt() != LAYOUT_SIGNATURE) {
            throw new IOException("file signature not found");
        }
        int version = dis.readInt();
        if (version != LAYOUT_VERSION && version != LAYOUT_OLD_VERSION) {
            throw new IOException("incompatible file version");
        }
        while (true) {
            int block = dis.readInt();
            int length = dis.readInt();
            if (block == LAYOUT_EOF) {
                break;
            }
            int count;
            switch (block) {
                case LAYOUT_KEYS:
                    count = dis.readInt();
                    int hash;
                    boolean found;
                    for (int i = 0; i < count; i++) {
                        hash = dis.readInt();
                        found = false;
                        for (int key = 0; key < keypad.length; key++) {
                            if (keypad[key].hashCode() == hash) {
                                if (version == LAYOUT_VERSION) {
                                    keypad[key].setVisible(dis.readBoolean());
                                }
                                snapOrigins[key] = dis.readInt();
                                snapModes[key] = dis.readInt();
                                snapOffsets[key].x = dis.readFloat();
                                snapOffsets[key].y = dis.readFloat();
                                found = true;
                                break;
                            }
                        }
                        if (!found) {
                            dis.skip(16);
                        }
                    }
                    break;
                case LAYOUT_SCALES:
                    count = dis.readInt();
                    // Layouts saved before a scale group was added keep the groups they have.
                    for (int i = 0; i < count; i++) {
                        float scale = dis.readFloat();
                        if (i < keyScales.length) {
                            keyScales[i] = scale;
                        }
                    }
                    break;
                case LAYOUT_COLORS:
                    count = dis.readInt();
                    if (count == colors.length) {
                        for (int i = 0; i < count; i++) {
                            colors[i] = dis.readInt();
                        }
                    } else {
                        dis.skip(count * 4);
                    }
                    break;
                case LAYOUT_CONTROL_SETTINGS:
                    count = dis.readInt();
                    for (int i = 0; i < count; i++) {
                        float scale = dis.readFloat();
                        if (i < individualKeyScales.length && !Float.isNaN(scale) && !Float.isInfinite(scale)) {
                            individualKeyScales[i] = VirtualControlGeometry.clamp(scale, 0.1f, 4f);
                        }
                    }
                    int savedNavigationMode = dis.readInt();
                    if (savedNavigationMode == NAVIGATION_DPAD || savedNavigationMode == NAVIGATION_JOYSTICK) {
                        navigationMode = savedNavigationMode;
                    }
                    break;
                default:
                    dis.skip(length);
                    break;
            }
        }
        keypad[KEY_DIAL].setVisible(false);
    }

    // The phone keys in the order they are listed, which leaves the retired key out.
    private static int phoneKey(int id) {
        return id < KEY_DIAL ? id : id + 1;
    }

    public String[] getKeyNames() {
        String[] names = new String[LETTER_KEYS_START - 1];
        for (int i = 0; i < names.length; i++) {
            names[i] = keypad[phoneKey(i)].getLabel();
        }
        return names;
    }

    public boolean[] getKeyVisibility() {
        boolean[] states = new boolean[LETTER_KEYS_START - 1];
        for (int i = 0; i < states.length; i++) {
            states[i] = !keypad[phoneKey(i)].isVisible();
        }
        return states;
    }

    public void setPhoneKeyHidden(int id, boolean hidden) {
        setKeyVisibility(phoneKey(id), hidden);
    }

    public String[] getLetterKeyNames() {
        String[] names = new String[KEYBOARD_SIZE - LETTER_KEYS_START];
        for (int i = 0; i < names.length; i++) {
            names[i] = keypad[LETTER_KEYS_START + i].getLabel();
        }
        return names;
    }

    public boolean[] getLetterKeysShown() {
        boolean[] states = new boolean[KEYBOARD_SIZE - LETTER_KEYS_START];
        for (int i = 0; i < states.length; i++) {
            states[i] = keypad[LETTER_KEYS_START + i].isVisible();
        }
        return states;
    }

    public void setLetterKeyShown(int id, boolean shown) {
        setKeyVisibility(LETTER_KEYS_START + id, !shown);
    }

    private void setKeyVisibility(int id, boolean hidden) {
        if (hidden) {
            releaseKey(keypad[id]);
        }
        keypad[id].setVisible(!hidden);
        snapKeys();
        repaint();
        notifyLayoutChanged();
    }

    public void setLayoutListener(LayoutListener listener) {
        this.listener = listener;
    }

    private void notifyLayoutChanged() {
        if (listener != null) {
            listener.layoutChanged(this);
        }
    }

    protected void releaseKey(VirtualKey key) {
        ArrayList<Integer> pointersToRelease = new ArrayList<>();
        for (Map.Entry<Integer, VirtualKey> entry : associatedKeys.entrySet()) {
            if (entry.getValue() == key) {
                pointersToRelease.add(entry.getKey());
            }
        }
        for (int pointer : pointersToRelease) {
            releasePointerKey(pointer);
        }
        key.setSelected(false);
    }

    private void pressScanCode(int scanCode) {
        Integer count = heldScanCounts.get(scanCode);
        if (count == null || count == 0) {
            Emulator.pressKey(scanCode, 0);
            heldScanCounts.put(scanCode, 1);
        } else {
            heldScanCounts.put(scanCode, count + 1);
        }
    }

    private void releaseScanCode(int scanCode) {
        Integer count = heldScanCounts.get(scanCode);
        if (count == null) {
            return;
        }
        if (count <= 1) {
            heldScanCounts.remove(scanCode);
            Emulator.pressKey(scanCode, 1);
        } else {
            heldScanCounts.put(scanCode, count - 1);
        }
    }

    private void startPointerKey(int pointer, VirtualKey key) {
        if (key == null || !key.isVisible()) {
            releasePointerKey(pointer);
            return;
        }
        VirtualKey previous = associatedKeys.put(pointer, key);
        if (previous == key) return;
        if (previous != null) {
            if (!hasScanCode(key, previous.getKeyCode())) releaseScanCode(previous.getKeyCode());
            if (previous.getSecondKeyCode() != 0 && !hasScanCode(key, previous.getSecondKeyCode()))
                releaseScanCode(previous.getSecondKeyCode());
            if (!associatedKeys.containsValue(previous)) previous.setSelected(false);
        }
        capturedPointers.add(pointer);
        key.setSelected(true);
        if (!hasScanCode(previous, key.getKeyCode())) pressScanCode(key.getKeyCode());
        if (key.getSecondKeyCode() != 0 && !hasScanCode(previous, key.getSecondKeyCode()))
            pressScanCode(key.getSecondKeyCode());
        repaint();
    }

    private static boolean hasScanCode(VirtualKey key, int scanCode) {
        return key != null && (key.getKeyCode() == scanCode
                || (key.getSecondKeyCode() != 0 && key.getSecondKeyCode() == scanCode));
    }

    private void releasePointerKey(int pointer) {
        VirtualKey key = associatedKeys.remove(pointer);
        joystickPointers.remove(pointer);
        if (key == null) {
            return;
        }
        releaseScanCode(key.getKeyCode());
        if (key.getSecondKeyCode() != 0) {
            releaseScanCode(key.getSecondKeyCode());
        }
        if (!associatedKeys.containsValue(key)) {
            key.setSelected(false);
        }
        repaint();
    }

    public void releaseKeys() {
        for (int pointer : new ArrayList<>(associatedKeys.keySet())) {
            releasePointerKey(pointer);
        }
        joystickPointers.clear();
        capturedPointers.clear();
        editorPointerId = -1;
        editedIndex = -1;
        editingJoystickGroup = false;
        joystickEditStartBounds = null;
        resizeEditing = false;
        skip = false;
        repaint();
    }

    protected void setSnap(int key, int origin, int mode) {
        snapOrigins[key] = origin;
        snapModes[key] = mode;
        snapOffsets[key] = new PointF();
        snapValid[key] = false;
    }

    private boolean findSnap(int target, int origin) {
        snapModes[target] = RectSnap.getSnap(keypad[target].getRect(), keypad[origin].getRect(), snapRadius, RectSnap.COARSE_MASK, true);
        if (snapModes[target] != RectSnap.NO_SNAP) {
            snapOrigins[target] = origin;
            snapOffsets[target].set(0, 0);
            for (VirtualKey aKeypad : keypad) {
                origin = snapOrigins[origin];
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
        if (snapOrigins[key] == SCREEN) {
            RectSnap.snap(keypad[key].getRect(), screen, snapModes[key], snapOffsets[key]);
            snapValid[key] = true;
        } else {
            if (!snapValid[snapOrigins[key]]) {
                snapKey(snapOrigins[key], level + 1);
            }
            RectSnap.snap(keypad[key].getRect(), keypad[snapOrigins[key]].getRect(), snapModes[key], snapOffsets[key]);
            snapValid[key] = true;
        }
    }

    protected void snapKeys() {
        obscuresVirtualScreen = false;
        for (int i = 0; i < keypad.length; i++) {
            snapKey(i, 0);
            VirtualKey key = keypad[i];
            if (screen != null) {
                RectF rect = key.getRect();
                rect.offsetTo(VirtualControlGeometry.clampPosition(rect.left, rect.width(), screen.width()),
                        VirtualControlGeometry.clampPosition(rect.top, rect.height(), screen.height()));
            }
            if (key.isVisible() && virtualScreen != null
                    && RectF.intersects(key.getRect(), virtualScreen)) {
                obscuresVirtualScreen = true;
            }
            key.corners = (int) (Math.min(key.getRect().width(), key.getRect().height()) * 0.25F);
        }
        if (layoutEditMode == LAYOUT_EOF) ensureFireOutsideNavigation();
    }

    private void highlightGroup(int group) {
        for (VirtualKey aKeypad : keypad) {
            aKeypad.setSelected(false);
        }
        if (group >= 0) {
            for (int key = 0; key < keyScaleGroups[group].length; key++) {
                keypad[keyScaleGroups[group][key]].setSelected(true);
            }
        }
    }

    public void setLayoutEditMode(int mode) {
        if (mode != LAYOUT_EOF && mode != LAYOUT_KEYS && mode != LAYOUT_SCALES
                && mode != LAYOUT_CONTROL_EDITOR) {
            throw new IllegalArgumentException("Unknown layout edit mode: " + mode);
        }
        boolean leavingEdit = layoutEditMode != LAYOUT_EOF && mode == LAYOUT_EOF;
        if (layoutEditMode != mode) {
            releaseKeys();
        }
        if (leavingEdit) {
            ensureFireOutsideNavigation();
            notifyLayoutChanged();
        }
        layoutEditMode = mode;
        editedIndex = -1;
        resizeEditing = false;
        if (mode == LAYOUT_SCALES) {
            highlightGroup(0);
        } else {
            highlightGroup(-1);
        }
        show();
        repaint();
    }

    /** Enters the per-control move and resize editor. */
    public void showControlEditor() {
        setLayoutEditMode(LAYOUT_CONTROL_EDITOR);
    }

    /** Ends layout editing and persists the finished layout through the listener. */
    public void finishControlEditor() {
        setLayoutEditMode(LAYOUT_EOF);
    }

    public void setNavigationMode(int mode) {
        if (mode != NAVIGATION_DPAD && mode != NAVIGATION_JOYSTICK) {
            throw new IllegalArgumentException("Unknown navigation mode: " + mode);
        }
        if (navigationMode == mode) {
            return;
        }
        releaseKeys();
        navigationMode = mode;
        ensureFireOutsideNavigation();
        repaint();
        notifyLayoutChanged();
    }

    public int getNavigationMode() {
        return navigationMode;
    }

    /** Sets uniform key opacity, preserving each configured RGB color. */
    public void setAlpha(int alpha) {
        int clampedAlpha = Math.max(0, Math.min(255, alpha));
        for (int i = 0; i < colors.length; i++) {
            colors[i] = (clampedAlpha << 24) | (colors[i] & 0x00FFFFFF);
        }
        repaint();
        notifyLayoutChanged();
    }

    public int getAlpha() {
        return (colors[BACKGROUND] >>> 24) & 0xFF;
    }

    private void resizeKey(int key, float size) {
        float adjustedSize = size * individualKeyScales[key];
        keypad[key].resize(key == KEY_SPACE ? adjustedSize * SPACE_KEY_COLUMNS : adjustedSize, adjustedSize);
        snapValid[key] = false;
    }

    private void resizeKeyGroup(int group) {
        float size = keySize * keyScales[group];
        for (int key = 0; key < keyScaleGroups[group].length; key++) {
            resizeKey(keyScaleGroups[group][key], size);
        }
    }

    @Override
    public void resize(RectF screen, RectF virtualScreen) {
        this.screen = screen;
        this.virtualScreen = virtualScreen;
        float width = screen.width();
        float height = screen.height();
        landscape = width > height;
        float maxSize = Math.max(screen.width(), screen.height());
        float minSize = Math.min(screen.width(), screen.height());
        boolean nonWide = maxSize / Math.max(1f, minSize) < 2;
        snapRadius = keyScales[0];
        // The letter keys are small; they stay out so the other keys keep their snap distance.
        for (int i = 1; i < SCALE_LETTERS; i++) {
            if (keyScales[i] < snapRadius) {
                snapRadius = keyScales[i];
            }
        }
        if (nonWide || landscape) {
            keySize = maxSize / 12F;
        } else {
            keySize = minSize / 6.5F;
        }
        minimumKeySize = Math.min(keySize, Math.max(minControlSize, minSize * 0.04f));
        float maxControlWidth = screen.width();
        for (int key = 0; key < individualKeyScales.length; key++) {
            float baseSize = baseKeySize(key);
            float maxKeyWidth = key == KEY_SPACE ? maxControlWidth / SPACE_KEY_COLUMNS : maxControlWidth;
            individualKeyScales[key] = VirtualControlGeometry.clampScale(individualKeyScales[key],
                    baseSize, minimumKeySize, Math.max(minimumKeySize, Math.min(maxKeyWidth, screen.height())));
        }
        snapRadius = keySize * snapRadius / 4;
        for (int group = 0; group < keyScaleGroups.length; group++) {
            resizeKeyGroup(group);
        }
        snapKeys();
        repaint();
    }

    private RectF navigationBounds() {
        RectF bounds = new RectF(keypad[NAV_KEY_IDS[0]].getRect());
        for (int i = 1; i < NAV_KEY_IDS.length; i++) {
            bounds.union(keypad[NAV_KEY_IDS[i]].getRect());
        }
        return bounds;
    }

    private void drawJoystick(Canvas canvas) {
        RectF bounds = navigationBounds();
        float radius = Math.min(bounds.width(), bounds.height()) * 0.49f;
        if (radius <= 0f) {
            return;
        }
        float cx = bounds.centerX();
        float cy = bounds.centerY();
        navigationPaint.setColor(colors[BACKGROUND]);
        navigationOutlinePaint.setColor(colors[OUTLINE]);
        canvas.drawCircle(cx, cy, radius, navigationPaint);
        canvas.drawCircle(cx, cy, radius, navigationOutlinePaint);

        String[] arrows = {
                ARROW_UP, ARROW_UP_RIGHT, ARROW_RIGHT, ARROW_DOWN_RIGHT,
                ARROW_DOWN, ARROW_DOWN_LEFT, ARROW_LEFT, ARROW_UP_LEFT
        };
        float arrowRadius = radius * 0.68f;
        float originalTextSize = textPaint.getTextSize();
        textPaint.setTextSize(Math.max(14f, radius * 0.38f));
        for (int i = 0; i < NAV_DIRECTION_COUNT; i++) {
            double angle = Math.toRadians(i * 45f - 90f);
            float x = cx + (float) Math.cos(angle) * arrowRadius;
            float y = cy + (float) Math.sin(angle) * arrowRadius - textCenterOffset;
            textPaint.setColor(keypad[NAV_KEY_IDS[i]].selected
                    ? colors[FOREGROUND_SELECTED] : colors[FOREGROUND]);
            canvas.drawText(arrows[i], x, y, textPaint);
        }
        textPaint.setTextSize(originalTextSize);

        if (joystickPointers.isEmpty()) {
            navigationPaint.setColor(colors[BACKGROUND_SELECTED]);
            canvas.drawCircle(cx, cy, radius * 0.28f, navigationPaint);
        } else {
            navigationPaint.setColor(colors[BACKGROUND_SELECTED]);
            for (PointF point : joystickPointers.values()) {
                float dx = point.x - cx;
                float dy = point.y - cy;
                float distance = (float) Math.sqrt(dx * dx + dy * dy);
                float maxDistance = radius * 0.48f;
                if (distance > maxDistance && distance > 0f) {
                    dx *= maxDistance / distance;
                    dy *= maxDistance / distance;
                }
                canvas.drawCircle(cx + dx, cy + dy, radius * 0.28f, navigationPaint);
            }
        }
    }

    public void paint(Canvas canvas) {
        if (!visible) {
            return;
        }
        boolean showJoystick = navigationMode == NAVIGATION_JOYSTICK
                && layoutEditMode != LAYOUT_KEYS
                && layoutEditMode != LAYOUT_SCALES;
        if (showJoystick) {
            drawJoystick(canvas);
        }
        for (int i = 0; i < keypad.length; i++) {
            VirtualKey key = keypad[i];
            if (key.visible && !(showJoystick && isNavigationKey(i))) {
                key.paint(canvas);
            }
        }
        if (layoutEditMode == LAYOUT_CONTROL_EDITOR && navigationMode == NAVIGATION_JOYSTICK) {
            RectF bounds = getNavigationBounds();
            navigationOutlinePaint.setColor(0xE0FFFFFF);
            canvas.drawOval(bounds, navigationOutlinePaint);
            float handleRadius = Math.max(8f, Math.min(bounds.width(), bounds.height()) * 0.11f);
            navigationPaint.setColor(0xE040B8FF);
            canvas.drawCircle(bounds.right, bounds.bottom, handleRadius, navigationPaint);
            navigationOutlinePaint.setColor(0xFFFFFFFF);
            canvas.drawCircle(bounds.right, bounds.bottom, handleRadius, navigationOutlinePaint);
        } else if (layoutEditMode == LAYOUT_CONTROL_EDITOR && editedIndex >= 0) {
            RectF rect = keypad[editedIndex].getRect();
            navigationOutlinePaint.setColor(0xE0FFFFFF);
            canvas.drawRoundRect(rect, Math.max(4, keypad[editedIndex].corners),
                    Math.max(4, keypad[editedIndex].corners), navigationOutlinePaint);
            float handleRadius = Math.max(8f, Math.min(rect.width(), rect.height()) * 0.14f);
            navigationPaint.setColor(0xE040B8FF);
            canvas.drawCircle(rect.right, rect.bottom, handleRadius, navigationPaint);
            navigationOutlinePaint.setColor(0xFFFFFFFF);
            canvas.drawCircle(rect.right, rect.bottom, handleRadius, navigationOutlinePaint);
        }
        if (layoutEditMode != LAYOUT_EOF && screen != null) {
            String hint = layoutEditMode == LAYOUT_CONTROL_EDITOR
                    ? "EDIT CONTROLS · drag to move / corner to resize"
                    : "LAYOUT EDIT · drag controls, choose Done to save";
            float maxWidth = Math.max(40f, screen.width() - 20f);
            float textSize = editorHintTextPaint.getTextSize();
            editorHintTextPaint.setTextSize(Math.min(textSize, textSize * maxWidth
                    / Math.max(1f, editorHintTextPaint.measureText(hint))));
            float textWidth = editorHintTextPaint.measureText(hint);
            float centerX = screen.centerX();
            float top = screen.top + 8f;
            RectF badge = new RectF(centerX - textWidth / 2f - 10f, top,
                    centerX + textWidth / 2f + 10f, top + editorHintTextPaint.getTextSize() + 14f);
            canvas.drawRoundRect(badge, 10f, 10f, editorHintPaint);
            canvas.drawText(hint, centerX, top + editorHintTextPaint.getTextSize() + 3f,
                    editorHintTextPaint);
            editorHintTextPaint.setTextSize(textSize);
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

    protected void repaint() {
        // Keys are configured before the keyboard is attached to its view.
        if (overlayView != null) {
            overlayView.postInvalidate();
        }
    }

    private boolean checkPointerHandled(float x, float y) {
        return virtualScreen == null || !virtualScreen.contains(x, y);
    }

    private int findKeyAt(float x, float y) {
        if (navigationMode == NAVIGATION_JOYSTICK && keypad[KEY_FIRE].contains(x, y)) return KEY_FIRE;
        for (int i = 0; i < keypad.length; i++) {
            if (navigationMode == NAVIGATION_JOYSTICK && layoutEditMode == LAYOUT_EOF && isNavigationKey(i)) continue;
            if (keypad[i].contains(x, y)) {
                return i;
            }
        }
        return -1;
    }

    private boolean isResizeHandle(RectF rect, float x, float y) {
        float handle = Math.max(18f, Math.min(rect.width(), rect.height()) * 0.28f);
        float dx = rect.right - x;
        float dy = rect.bottom - y;
        return dx >= 0f && dy >= 0f && dx <= handle && dy <= handle;
    }

    private float baseKeySize(int key) {
        for (int group = 0; group < keyScaleGroups.length; group++) {
            for (int groupKey : keyScaleGroups[group]) {
                if (groupKey == key) {
                    return keySize * keyScales[group];
                }
            }
        }
        return keySize;
    }

    private boolean moveControlTo(int index, float x, float y) {
        if (index < 0 || screen == null) {
            return false;
        }
        RectF rect = keypad[index].getRect();
        float left = VirtualControlGeometry.clampPosition(x - offsetX, rect.width(), screen.width());
        float top = VirtualControlGeometry.clampPosition(y - offsetY, rect.height(), screen.height());
        rect.offsetTo(left, top);
        snapModes[index] = RectSnap.NO_SNAP;
        for (int i = 0; i < keypad.length; i++) {
            if (i != index && keypad[i].isVisible() && findSnap(index, i)) {
                break;
            }
        }
        if (snapModes[index] == RectSnap.NO_SNAP) {
            snapModes[index] = RectSnap.getSnap(rect, screen, snapOffsets[index]);
            snapOrigins[index] = SCREEN;
            if (Math.abs(snapOffsets[index].x) <= snapRadius) {
                snapOffsets[index].x = 0;
            }
            if (Math.abs(snapOffsets[index].y) <= snapRadius) {
                snapOffsets[index].y = 0;
            }
        }
        snapValid[index] = false;
        snapKey(index, 0);
        snapKeys();
        repaint();
        return true;
    }

    private boolean resizeControl(int index, float x, float y) {
        if (index < 0 || screen == null) {
            return false;
        }
        float baseSize = baseKeySize(index);
        float deltaX = x - offsetX;
        float deltaY = y - offsetY;
        float scale = prevScale + Math.max(deltaX, deltaY) / Math.max(1f, baseSize);
        float maxKeyWidth = index == KEY_SPACE ? screen.width() / SPACE_KEY_COLUMNS : screen.width();
        float maxSize = Math.max(minimumKeySize,
                Math.min(maxKeyWidth, screen.height()));
        individualKeyScales[index] = VirtualControlGeometry.clampScale(scale, baseSize,
                minimumKeySize, maxSize);
        resizeKey(index, baseSize);
        snapKeys();
        repaint();
        return true;
    }

    private void beginJoystickGroupEdit(int pointer, float x, float y) {
        editingJoystickGroup = true;
        editedIndex = -1;
        editorPointerId = pointer;
        capturedPointers.add(pointer);
        joystickEditStartBounds = getNavigationBounds();
        resizeEditing = isResizeHandle(joystickEditStartBounds, x, y);
        offsetX = resizeEditing ? x : x - joystickEditStartBounds.left;
        offsetY = resizeEditing ? y : y - joystickEditStartBounds.top;
        for (int i = 0; i < NAV_DIRECTION_COUNT; i++) {
            int key = NAV_KEY_IDS[i];
            joystickEditStartRects[i] = new RectF(keypad[key].getRect());
            joystickEditStartScales[i] = individualKeyScales[key];
        }
        highlightGroup(-1);
        repaint();
    }

    private void anchorKeyToScreen(int key) {
        RectF rect = keypad[key].getRect();
        rect.offsetTo(VirtualControlGeometry.clampPosition(rect.left, rect.width(), screen.width()),
                VirtualControlGeometry.clampPosition(rect.top, rect.height(), screen.height()));
        snapOrigins[key] = SCREEN;
        snapModes[key] = RectSnap.getSnap(rect, screen, snapOffsets[key]);
        snapValid[key] = false;
    }

    private boolean moveJoystickGroup(float x, float y) {
        if (screen == null || joystickEditStartBounds == null) {
            return false;
        }
        float dx = x - offsetX - joystickEditStartBounds.left;
        float dy = y - offsetY - joystickEditStartBounds.top;
        float minDx = screen.left - joystickEditStartBounds.left;
        float maxDx = screen.right - joystickEditStartBounds.right;
        float minDy = screen.top - joystickEditStartBounds.top;
        float maxDy = screen.bottom - joystickEditStartBounds.bottom;
        dx = Math.max(minDx, Math.min(maxDx, dx));
        dy = Math.max(minDy, Math.min(maxDy, dy));
        for (int i = 0; i < NAV_DIRECTION_COUNT; i++) {
            int key = NAV_KEY_IDS[i];
            RectF rect = keypad[key].getRect();
            rect.set(joystickEditStartRects[i]);
            rect.offset(dx, dy);
            anchorKeyToScreen(key);
        }
        snapKeys();
        repaint();
        return true;
    }

    private boolean resizeJoystickGroup(float x, float y) {
        if (screen == null || joystickEditStartBounds == null) {
            return false;
        }
        float dimension = Math.max(1f, Math.max(joystickEditStartBounds.width(),
                joystickEditStartBounds.height()));
        float requestedFactor = 1f + Math.max(x - offsetX, y - offsetY) / dimension;
        float minFactor = 0.1f;
        for (int i = 0; i < NAV_DIRECTION_COUNT; i++) {
            RectF rect = joystickEditStartRects[i];
            minFactor = Math.max(minFactor, minimumKeySize / Math.max(1f, Math.min(rect.width(), rect.height())));
        }
        float maxFactor = Math.min(screen.width() / Math.max(1f, joystickEditStartBounds.width()),
                screen.height() / Math.max(1f, joystickEditStartBounds.height()));
        float factor = Math.max(minFactor, Math.min(maxFactor, requestedFactor));
        float centerX = joystickEditStartBounds.centerX();
        float centerY = joystickEditStartBounds.centerY();
        for (int i = 0; i < NAV_DIRECTION_COUNT; i++) {
            int key = NAV_KEY_IDS[i];
            RectF start = joystickEditStartRects[i];
            float width = start.width() * factor;
            float height = start.height() * factor;
            float keyCenterX = centerX + (start.centerX() - centerX) * factor;
            float keyCenterY = centerY + (start.centerY() - centerY) * factor;
            keypad[key].getRect().set(keyCenterX - width / 2f, keyCenterY - height / 2f,
                    keyCenterX + width / 2f, keyCenterY + height / 2f);
            float baseSize = baseKeySize(key);
            float maxKeyWidth = Math.min(screen.width(), screen.height());
            individualKeyScales[key] = VirtualControlGeometry.clampScale(
                    joystickEditStartScales[i] * factor, baseSize, minimumKeySize, maxKeyWidth);
            anchorKeyToScreen(key);
        }
        snapKeys();
        repaint();
        return true;
    }

    private void ensureFireOutsideNavigation() {
        if (navigationMode != NAVIGATION_JOYSTICK || screen == null || !keypad[KEY_FIRE].isVisible()) return;
        RectF fire = keypad[KEY_FIRE].getRect(), navigation = getNavigationBounds();
        if (!RectF.intersects(fire, navigation)) return;
        java.util.ArrayList<float[]> obstacles = new java.util.ArrayList<>();
        obstacles.add(new float[]{navigation.left,navigation.top,navigation.right,navigation.bottom});
        for (int i=0;i<keypad.length;i++) if (i!=KEY_FIRE && !isNavigationKey(i) && keypad[i].isVisible()) {
            RectF r=keypad[i].getRect();obstacles.add(new float[]{r.left,r.top,r.right,r.bottom});
        }
        float[] position=VirtualControlGeometry.findFreePosition(fire.left,fire.top,fire.width(),fire.height(),
                screen.width(),screen.height(),obstacles.toArray(new float[0][]));
        if (position!=null) {fire.offsetTo(position[0],position[1]);anchorKeyToScreen(KEY_FIRE);}
    }

    private RectF getNavigationBounds() {
        RectF bounds = new RectF(keypad[NAV_KEY_IDS[0]].getRect());
        for (int i = 1; i < NAV_KEY_IDS.length; i++) {
            bounds.union(keypad[NAV_KEY_IDS[i]].getRect());
        }
        return bounds;
    }

    private boolean updateJoystickPointer(int pointer, float x, float y) {
        RectF bounds = getNavigationBounds();
        if (!bounds.contains(x, y)) {
            releasePointerKey(pointer);
            joystickPointers.put(pointer, new PointF(bounds.centerX(), bounds.centerY()));
            repaint();
            return capturedPointers.contains(pointer);
        }
        capturedPointers.add(pointer);
        float radius = Math.max(1f, Math.min(bounds.width(), bounds.height()) * 0.5f);
        float dx = (x - bounds.centerX()) / radius;
        float dy = (y - bounds.centerY()) / radius;
        int direction = VirtualControlGeometry.directionFromDelta(dx, dy, JOYSTICK_DEAD_ZONE);
        if (direction == VirtualControlGeometry.CENTER) {
            releasePointerKey(pointer);
            joystickPointers.put(pointer, new PointF(bounds.centerX(), bounds.centerY()));
        } else {
            VirtualKey directionKey = keypad[NAV_KEY_IDS[direction]];
            if (associatedKeys.get(pointer) != directionKey) {
                startPointerKey(pointer, directionKey);
            }
            joystickPointers.put(pointer, new PointF(x, y));
        }
        repaint();
        return true;
    }

    @Override
    public boolean pointerPressed(int pointer, float x, float y) {
        if (skip) {
            return checkPointerHandled(x, y);
        }
        if (layoutEditMode != LAYOUT_EOF && editorPointerId != -1 && editorPointerId != pointer) {
            capturedPointers.add(pointer);
            return true;
        }

        switch (layoutEditMode) {
            case LAYOUT_EOF:
                if (navigationMode == NAVIGATION_JOYSTICK && !keypad[KEY_FIRE].contains(x, y)
                        && getNavigationBounds().contains(x, y)) {
                    vibrate();
                    return updateJoystickPointer(pointer, x, y);
                }
                int keyIndex = findKeyAt(x, y);
                if (keyIndex >= 0) {
                    vibrate();
                    startPointerKey(pointer, keypad[keyIndex]);
                    return true;
                }
                break;
            case LAYOUT_KEYS:
            case LAYOUT_CONTROL_EDITOR:
                if (layoutEditMode == LAYOUT_CONTROL_EDITOR
                        && navigationMode == NAVIGATION_JOYSTICK
                        && !keypad[KEY_FIRE].contains(x, y)
                        && getNavigationBounds().contains(x, y)) {
                    beginJoystickGroupEdit(pointer, x, y);
                    return true;
                }
                editedIndex = findKeyAt(x, y);
                if (editedIndex >= 0) {
                    capturedPointers.add(pointer);
                    editorPointerId = pointer;
                    RectF rect = keypad[editedIndex].getRect();
                    resizeEditing = layoutEditMode == LAYOUT_CONTROL_EDITOR && isResizeHandle(rect, x, y);
                    if (resizeEditing) {
                        offsetX = x;
                        offsetY = y;
                        prevScale = individualKeyScales[editedIndex];
                    } else {
                        offsetX = x - rect.left;
                        offsetY = y - rect.top;
                    }
                    keypad[editedIndex].setSelected(true);
                    repaint();
                    return true;
                }
                return checkPointerHandled(x, y);
            case LAYOUT_SCALES:
                int index = -1;
                for (int group = 0; group < keyScaleGroups.length && index < 0; group++) {
                    for (int key : keyScaleGroups[group]) {
                        if (keypad[key].contains(x, y)) {
                            index = group;
                            break;
                        }
                    }
                }
                if (index >= 0) {
                    editedIndex = index;
                    editorPointerId = pointer;
                    capturedPointers.add(pointer);
                    highlightGroup(index);
                    offsetX = x;
                    offsetY = y;
                    prevScale = keyScales[editedIndex];
                    repaint();
                    return true;
                }
                return checkPointerHandled(x, y);
        }
        return checkPointerHandled(x, y);
    }

    @Override
    public boolean pointerDragged(int pointer, float x, float y) {
        if (skip) {
            return checkPointerHandled(x, y);
        }
        switch (layoutEditMode) {
            case LAYOUT_EOF:
                if (navigationMode == NAVIGATION_JOYSTICK && joystickPointers.containsKey(pointer)) {
                    return updateJoystickPointer(pointer, x, y);
                }
                VirtualKey currentKey = associatedKeys.get(pointer);
                if (currentKey == null) {
                    boolean wasCaptured = capturedPointers.contains(pointer);
                    return pointerPressed(pointer, x, y) || wasCaptured;
                }
                if (currentKey.contains(x, y)) {
                    return true;
                }
                int keyIndex = findKeyAt(x, y);
                if (keyIndex >= 0) {
                    startPointerKey(pointer, keypad[keyIndex]);
                    return true;
                }
                releasePointerKey(pointer);
                return capturedPointers.contains(pointer) || checkPointerHandled(x, y);
            case LAYOUT_CONTROL_EDITOR:
                if (editingJoystickGroup && editorPointerId == pointer) {
                    return resizeEditing ? resizeJoystickGroup(x, y) : moveJoystickGroup(x, y);
                }
                if (editedIndex >= 0 && editorPointerId == pointer) {
                    if (resizeEditing) {
                        return resizeControl(editedIndex, x, y);
                    }
                    return moveControlTo(editedIndex, x, y);
                }
                return capturedPointers.contains(pointer) || checkPointerHandled(x, y);
            case LAYOUT_KEYS:
                if (editedIndex >= 0 && editorPointerId == pointer) {
                    return moveControlTo(editedIndex, x, y);
                }
                return capturedPointers.contains(pointer) || checkPointerHandled(x, y);
            case LAYOUT_SCALES:
                if (editedIndex >= 0 && editorPointerId == pointer) {
                    float dx = x - offsetX;
                    float dy = offsetY - y;
                    float delta = Math.abs(dx) > Math.abs(dy) ? dx : dy;
                    float scale = prevScale + delta / Math.max(screen.width(), screen.height());
                    if (Math.abs(1 - scale) <= SCALE_SNAP_RADIUS) {
                        scale = 1;
                    } else {
                        for (int i = 0; i < keyScales.length; i++) {
                            if (i != editedIndex && Math.abs(keyScales[i] - scale) <= SCALE_SNAP_RADIUS) {
                                scale = keyScales[i];
                                break;
                            }
                        }
                    }
                    float minScale = minimumKeySize / Math.max(1f, keySize);
                    keyScales[editedIndex] = VirtualControlGeometry.clamp(scale, minScale, 3f);
                    resizeKeyGroup(editedIndex);
                    snapKeys();
                    repaint();
                    return true;
                }
                return capturedPointers.contains(pointer) || checkPointerHandled(x, y);
        }
        return checkPointerHandled(x, y);
    }

    @Override
    public boolean pointerReleased(int pointer, float x, float y) {
        boolean hadKey = associatedKeys.containsKey(pointer);
        boolean wasCaptured = capturedPointers.remove(pointer);
        releasePointerKey(pointer);
        if (skip) {
            skip = false;
            return hadKey || wasCaptured || checkPointerHandled(x, y);
        }
        boolean wasEditing = editorPointerId == pointer
                && (editedIndex >= 0 || editingJoystickGroup);
        if (wasEditing) {
            if (layoutEditMode == LAYOUT_SCALES) {
                highlightGroup(-1);
            } else if (editedIndex >= 0) {
                keypad[editedIndex].setSelected(false);
            }
            editedIndex = -1;
            editingJoystickGroup = false;
            joystickEditStartBounds = null;
            editorPointerId = -1;
            resizeEditing = false;
            repaint();
        }
        return wasEditing || hadKey || wasCaptured || checkPointerHandled(x, y);
    }

    @Override
    public void show() {
        if (disposed) {
            return;
        }
        synchronized (waiter) {
            if (hiding) {
                hider.interrupt();
            }
        }
        visible = true;
        repaint();
    }

    @Override
    public void hide() {
        if (!disposed && delay > 0 && obscuresVirtualScreen) {
            synchronized (waiter) {
                waiter.notifyAll();
            }
        }
    }

    /** Releases all active input and stops the background visibility thread. */
    public void dispose() {
        if (disposed) {
            return;
        }
        releaseKeys();
        disposed = true;
        visible = false;
        overlayView = null;
        hider.interrupt();
    }

    @Override
    public void run() {
        while (!disposed) {
            try {
                synchronized (waiter) {
                    hiding = false;
                    waiter.notifyAll();
                    waiter.wait();
                    if (disposed) {
                        break;
                    }
                    hiding = true;
                }
                if (delay > 0) {
                    Thread.sleep(delay);
                }
                if (disposed) {
                    break;
                }
                visible = false;
                skip = true;
                repaint();
            } catch (InterruptedException interrupted) {
                if (disposed) {
                    break;
                }
            }
        }
    }

    @Override
    public boolean keyPressed(int keyCode) {
        for (VirtualKey aKeypad : keypad) {
            if (aKeypad.getKeyCode() == keyCode && aKeypad.getSecondKeyCode() == 0) {
                aKeypad.setSelected(true);
                repaint();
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
        for (VirtualKey aKeypad : keypad) {
            if (aKeypad.getKeyCode() == keyCode && aKeypad.getSecondKeyCode() == 0) {
                aKeypad.setSelected(false);
                repaint();
                break;
            }
        }
        return false;
    }

    private void vibrate() {
        if (feedback) Emulator.vibrate(FEEDBACK_DURATION);
    }

    public void setHideDelay(int delay) {
        this.delay = delay;
    }

    public void setColor(int color, int value) {
        colors[color] = value;
    }

    public void setHasHapticFeedback(boolean feedback) {
        this.feedback = feedback;
    }

    public void setButtonShape(int shape) {
        this.shape = shape;
    }

    public void setView(View view) {
        overlayView = view;
    }

}
