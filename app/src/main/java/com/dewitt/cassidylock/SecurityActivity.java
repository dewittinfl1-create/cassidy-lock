package com.dewitt.cassidylock;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Security center (v1.3.0): the parity features that are about the
 * locker itself rather than the protected apps —
 *  - Uninstall deterrent (device admin) with its honest limits.
 *    (Renamed from "uninstall protection" in v1.3.1 per Dot Round 7 /
 *    CLAIM-01: with an empty policy set it deters casual uninstalls;
 *    it does not, and must not claim to, prevent a determined removal.)
 *  - Intruder selfies: status + link to the gallery.
 *  - Offline recovery code: create / replace / remove.
 *  - Encrypted backup & restore of settings.
 *  - Notification access for the hide-notifications feature.
 *  - Unlock history.
 * Everything here sits behind the app gate like every admin surface.
 */
public class SecurityActivity extends AppCompatActivity {

    private TextView adminStatus;
    private MaterialButton btnAdmin;
    private TextView selfieStatus;
    private TextView recoveryStatus;
    private MaterialButton btnRecovery;
    private TextView notifStatus;
    private MaterialButton btnNotifAccess;
    private TextView heldStatus;
    private MaterialButton btnHeldReturn;
    private MaterialButton btnHeldDelete;

    private ActivityResultLauncher<Intent> adminLauncher;
    private ActivityResultLauncher<String> exportLauncher;
    private ActivityResultLauncher<String[]> importLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_security);
        SystemBarInsets.applyToContentRoot(this);

        adminStatus = findViewById(R.id.secAdminStatus);
        btnAdmin = findViewById(R.id.btnAdmin);
        selfieStatus = findViewById(R.id.secSelfieStatus);
        recoveryStatus = findViewById(R.id.secRecoveryStatus);
        btnRecovery = findViewById(R.id.btnRecoveryCode);
        notifStatus = findViewById(R.id.secNotifStatus);
        btnNotifAccess = findViewById(R.id.btnNotifAccess);
        heldStatus = findViewById(R.id.secHeldStatus);
        btnHeldReturn = findViewById(R.id.btnHeldReturn);
        btnHeldDelete = findViewById(R.id.btnHeldDelete);

        adminLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> refresh());
        exportLauncher = registerForActivityResult(
                new ActivityResultContracts.CreateDocument("application/octet-stream"),
                uri -> {
                    if (uri == null) return;
                    askPassphrase("Choose a backup passphrase",
                            "This passphrase encrypts the backup file. It is never stored — "
                                    + "if you lose it, the backup cannot be opened.",
                            passphrase -> {
                                try {
                                    String envelope = BackupManager.encrypt(passphrase,
                                            BackupManager.buildSettings(this).toString());
                                    try (java.io.OutputStream out =
                                                 getContentResolver().openOutputStream(uri)) {
                                        if (out == null) throw new java.io.IOException("no stream");
                                        out.write(envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                    }
                                    Toast.makeText(this, "Encrypted backup saved.",
                                            Toast.LENGTH_LONG).show();
                                } catch (Exception e) {
                                    Toast.makeText(this, "Backup failed: " + e.getMessage(),
                                            Toast.LENGTH_LONG).show();
                                }
                            });
                });
        importLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocument(),
                uri -> {
                    if (uri == null) return;
                    askPassphrase("Enter the backup passphrase",
                            "The passphrase this backup was encrypted with.",
                            passphrase -> {
                                String plain;
                                try {
                                    String envelope;
                                    try (java.io.InputStream in =
                                                 getContentResolver().openInputStream(uri)) {
                                        if (in == null) throw new java.io.IOException("no stream");
                                        // Bounded buffered read
                                        // (v1.3.2): a settings backup is
                                        // a few KB; never slurp an
                                        // unbounded file. (The v1.3.1
                                        // code used InputStream
                                        // .readNBytes(int) — API 33+,
                                        // while minSdk is 26; Dot's
                                        // Round 9 release finding.)
                                        java.io.ByteArrayOutputStream buf =
                                                new java.io.ByteArrayOutputStream();
                                        byte[] chunk = new byte[8192];
                                        int total = 0;
                                        int n;
                                        while ((n = in.read(chunk)) != -1) {
                                            total += n;
                                            if (total > 1_000_001) {
                                                throw new java.io.IOException("file too large");
                                            }
                                            buf.write(chunk, 0, n);
                                        }
                                        envelope = new String(buf.toByteArray(),
                                                java.nio.charset.StandardCharsets.UTF_8);
                                    }
                                    plain = BackupManager.decrypt(passphrase, envelope);
                                } catch (Exception e) {
                                    Toast.makeText(this,
                                            "Restore failed — wrong passphrase or damaged file. "
                                                    + "Nothing was changed.",
                                            Toast.LENGTH_LONG).show();
                                    return;
                                }
                                // v1.3.2 (C03): revalidate the admin
                                // gate IMMEDIATELY before applying —
                                // file picking and passphrase entry can
                                // outlast the gate timeout, and this
                                // screen's onResume check has already
                                // run by the time we get here. Evaluate
                                // any pending away-time first, then
                                // require a live gate session.
                                AppGate.onAppForegrounded(this);
                                if (PasswordManager.hasPassword(this)
                                        && !AppGate.isAuthenticated(this)) {
                                    Toast.makeText(this,
                                            "Your settings session expired — unlock Cassidy "
                                                    + "Lock again, then retry the restore. "
                                                    + "Nothing was changed.",
                                            Toast.LENGTH_LONG).show();
                                    Intent gate = new Intent(this, MainActivity.class);
                                    gate.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                                    startActivity(gate);
                                    finish();
                                    return;
                                }
                                try {
                                    String note = BackupManager.applySettings(this,
                                            new org.json.JSONObject(plain));
                                    Toast.makeText(this,
                                            "Settings restored. Your app password and recovery "
                                                    + "code were not part of the backup and are unchanged. "
                                                    + note,
                                            Toast.LENGTH_LONG).show();
                                    refresh();
                                } catch (Exception e) {
                                    // applySettings is transactional
                                    // (v1.3.2, C03): its message says
                                    // whether the rollback held.
                                    Toast.makeText(this,
                                            "Restore failed — " + e.getMessage(),
                                            Toast.LENGTH_LONG).show();
                                }
                            });
                });

        btnAdmin.setOnClickListener(v -> {
            if (isAdminActive()) {
                DevicePolicyManager dpm = (DevicePolicyManager)
                        getSystemService(DEVICE_POLICY_SERVICE);
                if (dpm != null) {
                    dpm.removeActiveAdmin(new ComponentName(this, AdminReceiver.class));
                }
                refresh();
            } else {
                Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                        new ComponentName(this, AdminReceiver.class));
                intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "Cassidy Lock only uses device admin to stop casual uninstalls. "
                                + "It requests no device policies and cannot wipe, lock, or "
                                + "manage this phone.");
                try {
                    adminLauncher.launch(intent);
                } catch (Exception e) {
                    Toast.makeText(this, "Couldn't open the device-admin screen.",
                            Toast.LENGTH_LONG).show();
                }
            }
        });

        findViewById(R.id.btnSelfies).setOnClickListener(v ->
                startActivity(new Intent(this, SelfiesActivity.class)));

        btnRecovery.setOnClickListener(v -> {
            if (RecoveryManager.hasCode(this)) {
                new MaterialAlertDialogBuilder(this)
                        .setTitle("Recovery code")
                        .setMessage("A recovery code is already set on this phone. "
                                + "Replace it with a fresh one? The old code stops working "
                                + "the moment the new one is created.")
                        .setPositiveButton("Replace it", (d, w) -> createRecoveryCode())
                        .setNeutralButton("Remove it", (d, w) -> {
                            RecoveryManager.clear(this);
                            refresh();
                        })
                        .setNegativeButton("Keep it", null)
                        .show();
            } else {
                createRecoveryCode();
            }
        });

        findViewById(R.id.btnBackupExport).setOnClickListener(v ->
                exportLauncher.launch("cassidy-lock-backup.clb"));
        findViewById(R.id.btnBackupImport).setOnClickListener(v ->
                importLauncher.launch(new String[]{"application/octet-stream", "*/*"}));

        btnNotifAccess.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, "Couldn't open notification access settings.",
                        Toast.LENGTH_LONG).show();
            }
        });

        // v1.3.2 (C02 / NOTIF-01): authenticated inspect + release +
        // delete for held notifications. This screen is behind the app
        // gate (AUTH-03), so this is the owner's safe management path —
        // including when hold-and-return has been switched off or
        // notification access revoked, which is exactly when held
        // items could otherwise be stranded.
        btnHeldReturn.setOnClickListener(v -> {
            if (NotificationGuardService.releaseAllHeld(this)) {
                Toast.makeText(this, "Held notifications returned.",
                        Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "They can't be returned right now — Cassidy Lock's "
                        + "own notifications are off or the return channel is blocked. "
                        + "Your held notifications are kept, not deleted.",
                        Toast.LENGTH_LONG).show();
            }
            refresh();
        });
        btnHeldDelete.setOnClickListener(v -> new MaterialAlertDialogBuilder(this)
                .setTitle("Delete held notifications?")
                .setMessage("These notifications were held while their apps were locked. "
                        + "Deleting drops the held copies for good — they will not be "
                        + "returned on unlock. The original apps are not affected.")
                .setPositiveButton("Delete them", (d, w) -> {
                    NotificationGuardService.deleteAllHeld(this);
                    Toast.makeText(this, "Held notifications deleted.",
                            Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton("Keep them", null)
                .show());

        findViewById(R.id.btnHistory).setOnClickListener(v ->
                startActivity(new Intent(this, HistoryActivity.class)));

        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v1.3.1 (AUTH-03 consistency): every admin surface bounces to
        // the gate when the gate session isn't live — SecurityActivity
        // was the one admin screen relying on entry routing alone.
        if (PasswordManager.hasPassword(this) && !AppGate.isAuthenticated(this)) {
            Intent gate = new Intent(this, MainActivity.class);
            gate.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(gate);
            finish();
            return;
        }
        refresh();
    }

    private boolean isAdminActive() {
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
        return dpm != null && dpm.isAdminActive(new ComponentName(this, AdminReceiver.class));
    }

    private void createRecoveryCode() {
        String code = RecoveryManager.generate(this);
        if (code == null) {
            // v1.3.2 (C03 / DATA-02): the code's hash couldn't be
            // saved — never display a code that isn't actually stored.
            Toast.makeText(this, "The recovery code couldn't be saved (storage error). "
                    + "Nothing was changed — please try again.", Toast.LENGTH_LONG).show();
            refresh();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("Your recovery code")
                .setMessage(code + "\n\nWrite this down somewhere safe that is NOT this phone. "
                        + "It is the only way back in if you forget your Cassidy Lock password — "
                        + "it never leaves this phone and there is no email reset. "
                        + "This is the only time the code is shown.")
                .setPositiveButton("I've saved it", null)
                .show();
        refresh();
    }

    private void askPassphrase(String title, String message,
                               java.util.function.Consumer<String> onPassphrase) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("Passphrase (8+ characters)");
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        frame.setPadding(pad, pad / 2, pad, 0);
        frame.addView(input);
        new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(message)
                .setView(frame)
                .setPositiveButton("Continue", (d, w) -> {
                    String pw = input.getText().toString();
                    if (pw.length() < 8) {
                        Toast.makeText(this, "Passphrase needs at least 8 characters.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    onPassphrase.accept(pw);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void refresh() {
        boolean admin = isAdminActive();
        adminStatus.setText(admin
                ? "On — Cassidy Lock can't be uninstalled until this is turned off "
                + "(and turning it off needs your app password, right here)."
                : "Off — anyone holding the phone could uninstall Cassidy Lock from App info.");
        btnAdmin.setText(admin ? "Turn off uninstall deterrent" : "Turn on uninstall deterrent");

        int selfies = SelfieStore.list(this).size();
        selfieStatus.setText(Prefs.selfieEnabled(this)
                ? (selfies == 0
                        ? "On — no failed-attempt photos yet."
                        : "On — " + selfies + " photo(s) from failed unlock attempts.")
                : "Off — turn it on in Settings → Lock behavior.");

        boolean hasCode = RecoveryManager.hasCode(this);
        recoveryStatus.setText(hasCode
                ? "Set — the code you saved is the way back in if you forget your app password."
                : "Not set — without one, a forgotten app password means starting over.");
        btnRecovery.setText(hasCode ? "Manage recovery code" : "Create recovery code");

        boolean granted = notificationAccessGranted();
        notifStatus.setText(granted
                ? "Notification access: granted — held notifications work when the option is on in Settings."
                : "Notification access: not granted — Android asks for this once before Cassidy Lock "
                + "can hold a locked app's notifications.");
        btnNotifAccess.setVisibility(granted ? View.GONE : View.VISIBLE);

        // Held notifications: count + summaries (inspect), with the
        // return/delete controls visible only when there is something
        // to manage (v1.3.2, C02).
        java.util.List<String> held = NotificationGuardService.heldSummaries(this);
        if (held.isEmpty()) {
            heldStatus.setText("Held notifications: none right now.");
            btnHeldReturn.setVisibility(View.GONE);
            btnHeldDelete.setVisibility(View.GONE);
        } else {
            StringBuilder sb = new StringBuilder("Held notifications: " + held.size()
                    + " — held copies are kept for at most 7 days and at most 50 items.\n");
            for (String line : held) {
                sb.append("\n• ").append(line);
            }
            heldStatus.setText(sb.toString());
            btnHeldReturn.setVisibility(View.VISIBLE);
            btnHeldDelete.setVisibility(View.VISIBLE);
        }
    }

    private boolean notificationAccessGranted() {
        String flat = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        return flat != null && flat.contains(getPackageName());
    }
}
