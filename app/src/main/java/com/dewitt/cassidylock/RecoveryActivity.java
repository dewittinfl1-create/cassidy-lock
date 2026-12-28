package com.dewitt.cassidylock;

import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Recovery-code entry (v1.3.0): the offline way back in when the app
 * password is forgotten. The user types the recovery code they saved
 * when they created it (Security → Recovery code); a match arms the
 * one-time password-reset window (Prefs.armRecoveryReset) and returns
 * RESULT_OK to GateActivity, which switches into its setup flow so a
 * new app password is chosen and test-entered immediately.
 *
 * Attempts share the app password's persistent throttling, so the code
 * cannot be brute-forced here. This screen is deliberately NOT part of
 * the admin set: it exists precisely for when the owner is locked out
 * of the gate.
 */
public class RecoveryActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recovery);
        SystemBarInsets.applyToContentRoot(this);

        EditText code = findViewById(R.id.recoveryCode);
        TextView error = findViewById(R.id.recoveryError);
        Button button = findViewById(R.id.btnRecoveryCheck);

        button.setOnClickListener(v -> {
            long waitMs = PasswordManager.throttleRemainingMs(this);
            if (waitMs > 0) {
                error.setText("Too many wrong tries. Wait "
                        + Math.max(1, waitMs / 1000) + " seconds and try again.");
                return;
            }
            PasswordManager.VerifyResult result =
                    RecoveryManager.verifyDetailed(this, code.getText().toString());
            if (result == PasswordManager.VerifyResult.MATCH) {
                PasswordManager.recordSuccess(this);
                Prefs.armRecoveryReset(this);
                setResult(RESULT_OK);
                finish();
            } else if (result == PasswordManager.VerifyResult.ERROR) {
                // Internal failure (PBKDF2 provider / corrupt verifier):
                // NOT a wrong code — no failure recorded, distinct
                // message (Dot Round 7, M04).
                error.setText("Something went wrong checking that code (internal error). "
                        + "That was not counted as a wrong try — please try again.");
                code.setText("");
            } else {
                PasswordManager.recordFailure(this);
                HistoryLog.record(this, HistoryLog.GATE_FAILED, "", "recovery code");
                code.setText("");
                long nowWaiting = PasswordManager.throttleRemainingMs(this);
                if (nowWaiting > 0) {
                    error.setText("That code doesn't match. Too many wrong tries — wait "
                            + Math.max(1, nowWaiting / 1000) + " seconds.");
                } else {
                    error.setText("That code doesn't match the one saved on this phone. "
                            + "Check the dashes and try again.");
                }
            }
        });
    }
}
