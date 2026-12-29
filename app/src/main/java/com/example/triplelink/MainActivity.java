package com.example.triplelink;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.widget.TextView;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView text = new TextView(this);
        text.setTextSize(24);
        text.setPadding(40, 120, 40, 40);
        text.setText("It works!\nAndroid " + Build.VERSION.RELEASE
                + "\nCPU: " + Build.SUPPORTED_ABIS[0]);
        setContentView(text);
    }
}
