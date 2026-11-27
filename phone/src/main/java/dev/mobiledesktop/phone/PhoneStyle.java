package dev.mobiledesktop.phone;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

final class PhoneStyle {
    static final int GREEN = 0xff176b5b, BG = 0xfff4f7f6, INK = 0xff203632, MUTED = 0xff5c716b, CARD = 0xffffffff;
    private final Context context;
    PhoneStyle(Context context) { this.context = context; }

    int dp(int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }
    GradientDrawable fill(int color, int radius) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }
    LinearLayout column() {
        var box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }
    TextView text(String copy, int size, int color, boolean bold) {
        var view = new TextView(context);
        view.setText(copy);
        view.setTextColor(color);
        view.setTextSize(size);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }
    TextView action(String copy, int foreground, int background, Runnable click) {
        var view = text(copy, 15, foreground, true);
        view.setMinHeight(dp(48));
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12), dp(8), dp(12), dp(8));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x2273968c), fill(background, 12), null));
        view.setOnClickListener(v -> click.run());
        return view;
    }
    void add(LinearLayout parent, android.view.View child, int marginTop) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(marginTop);
        parent.addView(child, params);
    }
}
