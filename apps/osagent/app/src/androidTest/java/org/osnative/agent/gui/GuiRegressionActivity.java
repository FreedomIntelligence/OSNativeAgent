package org.osnative.agent.gui;

import android.app.Activity;
import android.content.Intent;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.EditText;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Standalone test-APK UI: framework only, without target-APK dependencies. */
public final class GuiRegressionActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if ("scroll".equals(getIntent().getStringExtra("page"))) scrollPage();
        else if ("text_readback_departure".equals(getIntent().getStringExtra("page"))) textReadbackDeparture();
        else pickerPage(false);
    }


    private void textReadbackDeparture() {
        LinearLayout root = column();
        root.addView(label("Post-write readback fixture"));
        EditText editor = new EditText(this);
        editor.setSingleLine(true);
        editor.setContentDescription("Text receipt test editor");
        root.addView(editor);
        setContentView(root);
        getPreferences(MODE_PRIVATE).edit().clear().commit();
        editor.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            public void onTextChanged(CharSequence text, int start, int before, int count) {}
            public void afterTextChanged(Editable text) {
                if (text.length() == 0) return;
                getPreferences(MODE_PRIVATE).edit()
                    .putString("written_text", text.toString())
                    .putInt("writes", getPreferences(MODE_PRIVATE).getInt("writes", 0) + 1).commit();
                // The write is real, but its source node and then active App
                // disappear before the controller can confirm the readback.
                editor.setVisibility(View.GONE);
                root.removeView(editor);
                startActivity(new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        });
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }
    private TextView label(String value) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(20);
        view.setPadding(20, 20, 20, 20);
        return view;
    }
    private Button button(String value, Runnable clicked) {
        Button view = new Button(this);
        view.setText(value);
        view.setOnClickListener(ignored -> clicked.run());
        return view;
    }
    private void pickerPage(boolean opened) {
        LinearLayout root = column();
        root.addView(label(opened ? "Date picker" : "Booking form"));
        root.addView(button(opened ? "Previous month" : "Open picker", () -> pickerPage(true)));
        root.addView(button(opened ? "Next month" : "Guests", () -> root.addView(label("Unexpected old-node click"))));
        setContentView(root);
    }
    private void scrollPage() {
        LinearLayout root = column();
        View[] panel = new View[1];
        root.addView(button("Switch page", () -> {
            root.removeView(panel[0]);
            LinearLayout staticPage = column();
            staticPage.addView(label("Static page"));
            panel[0] = staticPage;
            root.addView(panel[0], new LinearLayout.LayoutParams(-1, 0, 1));
        }));
        LinearLayout rows = column();
        for (int i = 0; i < 60; i++) rows.addView(label("Row " + i));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(rows);
        panel[0] = scroll;
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }
}
