package com.dewitt.cassidylock;

import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Shows a crash report saved by CrashReporter after an uncaught exception.
 * MainActivity routes here instead of showing the main UI whenever a saved
 * report exists, so a crash can never loop silently: the user sees the full
 * stack trace (screenshot-able / selectable), clears it, and continues into
 * the app. Built only from framework widgets so this screen itself has the
 * smallest possible failure surface.
 */
public class CrashActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_crash);
        SystemBarInsets.applyToContentRoot(this);

        TextView trace = findViewById(R.id.crashTrace);
        trace.setText(CrashReporter.readCrash(this));

        findViewById(R.id.btnCrashContinue).setOnClickListener(v -> {
            CrashReporter.clearCrash(this);
            Intent main = new Intent(this, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(main);
            finish();
        });

        findViewById(R.id.btnCrashClose).setOnClickListener(v -> finish());
    }
}
