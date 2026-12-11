package com.marketedge.app;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small toolkit that builds the light, card-based MarketEdge look in code. */
final class Ui {
    static final int BG = 0xFFF6F7F9;
    static final int SURFACE = 0xFFFFFFFF;
    static final int INK = 0xFF0E1116;
    static final int MUTED = 0xFF5D6472;
    static final int LINE = 0xFFE4E6EB;
    static final int SOFT = 0xFFF1F2F5;
    static final int ACCENT = 0xFF2536C7;
    static final int ACCENT_SOFT = 0xFFEBEEFF;
    static final int YES = 0xFF0A7440;
    static final int YES_LINE = 0xFFBFE3CD;
    static final int YES_SOFT = 0xFFE7F5EC;
    static final int NO = 0xFFB42828;
    static final int NO_LINE = 0xFFF2C6C6;
    static final int NO_SOFT = 0xFFFDECEC;
    static final int GOLD = 0xFF8A5A00;
    static final int GOLD_SOFT = 0xFFFFF3D6;

    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Activity activity;
    private final Typeface headline;
    private final Typeface medium;

    Ui(Activity activity) {
        this.activity = activity;
        headline = Typeface.create("sans-serif-condensed", Typeface.BOLD);
        medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    int dp(float value) {
        return Math.round(activity.getResources().getDisplayMetrics().density * value);
    }

    Drawable icon(String name) {
        int id = activity.getResources().getIdentifier(name, "drawable", activity.getPackageName());
        return id == 0 ? null : activity.getDrawable(id);
    }

    GradientDrawable shape(int fill, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    /** Gives a view a shaped background plus touch ripple. */
    void clickable(View view, GradientDrawable background, Runnable action) {
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1A0E1116), background, null));
        view.setClickable(true);
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
    }

    TextView text(CharSequence value, float sp, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setLineSpacing(dp(2), 1f);
        return view;
    }

    TextView strong(CharSequence value, float sp, int color) {
        TextView view = text(value, sp, color);
        view.setTypeface(medium);
        return view;
    }

    TextView headline(CharSequence value, float sp) {
        TextView view = text(value, sp, INK);
        view.setTypeface(headline);
        view.setLineSpacing(0, 1f);
        view.setLetterSpacing(-0.01f);
        return view;
    }

    TextView big(CharSequence value, float sp, int color) {
        TextView view = headline(value, sp);
        view.setTextColor(color);
        return view;
    }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    LinearLayout card() {
        LinearLayout card = column();
        card.setBackground(shape(SURFACE, 20, LINE));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setElevation(dp(1));
        return card;
    }

    LinearLayout clickableCard(Runnable action) {
        LinearLayout card = card();
        clickable(card, shape(SURFACE, 20, LINE), action);
        return card;
    }

    View space(int height) {
        View view = new View(activity);
        view.setLayoutParams(new LinearLayout.LayoutParams(1, dp(height)));
        return view;
    }

    View divider() {
        View view = new View(activity);
        view.setBackgroundColor(0xFFECEEF2);
        view.setLayoutParams(new LinearLayout.LayoutParams(MATCH, Math.max(1, dp(0.8f))));
        return view;
    }

    LinearLayout.LayoutParams fill() {
        return new LinearLayout.LayoutParams(MATCH, WRAP);
    }

    LinearLayout.LayoutParams fillWithGap(int bottom) {
        LinearLayout.LayoutParams params = fill();
        params.bottomMargin = dp(bottom);
        return params;
    }

    LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, WRAP, 1);
    }

    LinearLayout.LayoutParams margins(int width, int height, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    /** A percent pill like "62%": green outline for YES, red for NO. */
    TextView pill(String value, boolean yes) {
        TextView view = strong(value, 16, yes ? YES : NO);
        view.setGravity(Gravity.CENTER);
        view.setMinWidth(dp(62));
        view.setPadding(dp(10), 0, dp(10), 0);
        view.setBackground(shape(SURFACE, 20, yes ? YES_LINE : NO_LINE));
        view.setLayoutParams(margins(WRAP, dp(40), 8, 0, 0, 0));
        return view;
    }

    /** Small rounded label, e.g. "Lean YES +11¢". */
    TextView badge(String value, int fg, int bg) {
        TextView view = strong(value, 12.5f, fg);
        view.setGravity(Gravity.CENTER);
        view.setSingleLine();
        view.setPadding(dp(10), dp(4), dp(10), dp(4));
        view.setBackground(shape(bg, 13, 0));
        return view;
    }

    TextView chip(String label, boolean selected, Runnable action) {
        TextView view = strong(label, 14.5f, selected ? SURFACE : INK);
        view.setGravity(Gravity.CENTER);
        view.setSingleLine();
        view.setPadding(dp(16), 0, dp(16), 0);
        clickable(view, shape(selected ? INK : SURFACE, 20, selected ? INK : 0xFFDCDFE5), action);
        view.setLayoutParams(margins(WRAP, dp(40), 0, 0, 8, 0));
        return view;
    }

    TextView primaryButton(String label, int fill, Runnable action) {
        TextView view = strong(label, 16, SURFACE);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(16), 0, dp(16), 0);
        clickable(view, shape(fill, 27, 0), action);
        view.setMinHeight(dp(52));
        return view;
    }

    TextView outlineButton(String label, int color, int stroke, Runnable action) {
        TextView view = strong(label, 16, color);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(16), 0, dp(16), 0);
        GradientDrawable background = shape(SURFACE, 27, 0);
        background.setStroke(dp(1.5f), stroke);
        clickable(view, background, action);
        view.setMinHeight(dp(52));
        return view;
    }

    ImageView roundIcon(String name, String description, Runnable action) {
        ImageView view = new ImageView(activity);
        view.setImageDrawable(icon(name));
        view.setImageTintList(ColorStateList.valueOf(INK));
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setContentDescription(description);
        clickable(view, shape(SURFACE, 22, LINE), action);
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        return view;
    }

    ImageView plainIcon(String name, int tint, int sizeDp) {
        ImageView view = new ImageView(activity);
        view.setImageDrawable(icon(name));
        view.setImageTintList(ColorStateList.valueOf(tint));
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return view;
    }

    /** Thin progress-style bar showing a 0..1 share, like Kalshi's outcome lines. */
    View shareBar(double fraction, int color) {
        FrameLayout track = new FrameLayout(activity);
        View fillView = new View(activity);
        fillView.setBackground(shape(color, 2, 0));
        double clamped = Math.max(0.02, Math.min(1, fraction));
        track.addView(fillView, new FrameLayout.LayoutParams(0, dp(3)));
        track.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int width = (int) ((r - l) * clamped);
            if (fillView.getLayoutParams().width != width) {
                fillView.getLayoutParams().width = width;
                fillView.post(fillView::requestLayout);
            }
        });
        track.setLayoutParams(margins(MATCH, dp(3), 0, 6, 0, 0));
        return track;
    }

    /** A row that toggles a hidden body open and closed. */
    LinearLayout disclosure(String title, String hint, View body, boolean open) {
        LinearLayout wrapper = column();
        LinearLayout header = row();
        header.setPadding(0, dp(14), 0, dp(14));
        TextView name = strong(title, 16, INK);
        header.addView(name, weight());
        TextView right = text(hint, 14, MUTED);
        right.setSingleLine();
        right.setEllipsize(TextUtils.TruncateAt.END);
        right.setMaxWidth(dp(180));
        header.addView(right);
        ImageView chevron = plainIcon("ic_chevron", MUTED, 18);
        chevron.setRotation(open ? 90 : 0);
        header.addView(chevron);
        body.setVisibility(open ? View.VISIBLE : View.GONE);
        clickable(header, shape(SURFACE, 0, 0), () -> {
            boolean show = body.getVisibility() != View.VISIBLE;
            body.setVisibility(show ? View.VISIBLE : View.GONE);
            chevron.setRotation(show ? 90 : 0);
        });
        wrapper.addView(divider());
        wrapper.addView(header, fill());
        wrapper.addView(body, fill());
        return wrapper;
    }
}
