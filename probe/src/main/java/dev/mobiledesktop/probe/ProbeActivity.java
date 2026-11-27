package dev.mobiledesktop.probe;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class ProbeActivity extends Activity {
    private int clicks;
    private TextView state;
    private Button counter;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        clicks = saved == null ? 0 : saved.getInt("clicks");
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(12 * getResources().getDisplayMetrics().density);
        page.setPadding(padding, padding, padding, padding);
        page.setBackgroundColor(getColor(R.color.probe_color));
        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(22);
        page.addView(title);
        state = new TextView(this);
        page.addView(state);
        counter = new Button(this);
        counter.setOnClickListener(v -> {
            clicks++;
            update();
            Log.i("DesktopProbe", getPackageName() + " display=" + getDisplay().getDisplayId()
                    + " task=" + getTaskId() + " clicks=" + clicks);
        });
        page.addView(counter);
        setContentView(page);
        update();
    }

    private void update() {
        Configuration config = getResources().getConfiguration();
        state.setText("显示 " + getDisplay().getDisplayId() + " · Task " + getTaskId()
                + " · " + (isInMultiWindowMode() ? "多窗口" : "非多窗口")
                + "\n" + config.screenWidthDp + " × " + config.screenHeightDp + " dp");
        counter.setText("点按计数：" + clicks);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        update();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putInt("clicks", clicks);
        super.onSaveInstanceState(out);
    }
}
