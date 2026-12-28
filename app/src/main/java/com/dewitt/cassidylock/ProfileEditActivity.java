package com.dewitt.cassidylock;

import android.Manifest;
import android.app.TimePickerDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.switchmaterial.SwitchMaterial;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Profile editor (v1.3.0), written against the Profiles storage model:
 * a profile is a name, an app set, a day set, a time window
 * (start == end means all day), a set of Wi-Fi SSIDs, and a set of
 * Bluetooth device addresses. A profile with an EMPTY app set is a
 * trust profile — there is no separate trust switch, because that's
 * exactly what the engine (Profiles.evaluate) implements. Bluetooth
 * matching is by device address (names aren't unique or stable), so
 * the picker lists the phone's paired devices by name and stores the
 * chosen addresses.
 */
public class ProfileEditActivity extends AppCompatActivity {

    public static final String EXTRA_PROFILE_ID = "profile_id";

    private Profiles.Profile profile;
    private boolean isNew;
    private EditText nameInput;
    private SwitchMaterial scheduleSwitch;
    private TextView startText;
    private TextView endText;
    private CheckBox[] dayBoxes;
    private EditText ssidInput;
    private LinearLayout btList;
    private TextView btStatus;
    private TextView appsSummary;
    private ActivityResultLauncher<Intent> appsLauncher;
    /** v1.3.1: BLUETOOTH_CONNECT is requested just-in-time — here, at
     *  trust configuration, never during onboarding. */
    private ActivityResultLauncher<String> btPermissionLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_profile_edit);
        SystemBarInsets.applyToContentRoot(this);

        long id = getIntent().getLongExtra(EXTRA_PROFILE_ID, -1);
        profile = null;
        if (id >= 0) {
            for (Profiles.Profile p : Profiles.list(this)) {
                if (p.id == id) {
                    profile = p;
                    break;
                }
            }
        }
        isNew = profile == null;
        if (isNew) {
            profile = new Profiles.Profile();
            profile.id = System.currentTimeMillis();
            profile.enabled = true;
        }

        nameInput = findViewById(R.id.profileEditName);
        scheduleSwitch = findViewById(R.id.profileEditSchedule);
        startText = findViewById(R.id.profileEditStart);
        endText = findViewById(R.id.profileEditEnd);
        ssidInput = findViewById(R.id.profileEditSsid);
        btList = findViewById(R.id.profileEditBtList);
        btStatus = findViewById(R.id.profileEditBtStatus);
        appsSummary = findViewById(R.id.profileEditAppsSummary);
        dayBoxes = new CheckBox[]{
                findViewById(R.id.dayMon), findViewById(R.id.dayTue),
                findViewById(R.id.dayWed), findViewById(R.id.dayThu),
                findViewById(R.id.dayFri), findViewById(R.id.daySat),
                findViewById(R.id.daySun)};

        nameInput.setText(profile.name);
        scheduleSwitch.setChecked(profile.startMin != profile.endMin);
        for (int i = 0; i < 7; i++) {
            dayBoxes[i].setChecked((profile.daysMask & (1 << i)) != 0);
        }
        ssidInput.setText(String.join("\n", profile.ssids));
        refreshTimes();
        buildBtList();
        refreshAppsSummary();

        appsLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    // The picker edited the stored copy; reload our pkgs.
                    for (Profiles.Profile p : Profiles.list(this)) {
                        if (p.id == profile.id) {
                            profile.pkgs = p.pkgs;
                            break;
                        }
                    }
                    refreshAppsSummary();
                });

        btPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> buildBtList());

        startText.setOnClickListener(v -> pickTime(true));
        endText.setOnClickListener(v -> pickTime(false));

        findViewById(R.id.btnProfileEditApps).setOnClickListener(v -> {
            // The picker edits the profile in storage — persist the
            // in-progress form first so it has the current profile.
            collectIntoProfile();
            persist();
            Intent intent = new Intent(this, AppListActivity.class);
            intent.putExtra(AppListActivity.EXTRA_MODE, AppListActivity.MODE_PROFILE);
            intent.putExtra(AppListActivity.EXTRA_PROFILE_ID, profile.id);
            appsLauncher.launch(intent);
        });

        findViewById(R.id.btnProfileSave).setOnClickListener(v -> {
            collectIntoProfile();
            if (profile.name.trim().isEmpty()) {
                Toast.makeText(this, "Give the profile a name first.",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            // v1.3.1 (Dot Round 7, M03 / TRUST-01): a profile with no
            // apps chosen is a TRUST profile — while it is active,
            // NOTHING is locked. That state must be explicitly
            // owner-enabled, never a silent side effect of saving an
            // empty app list, so saving one takes an explicit
            // confirmation that says what it does.
            if (profile.enabled && profile.isTrust()) {
                new MaterialAlertDialogBuilder(this)
                        .setTitle("Enable a trust profile?")
                        .setMessage("This profile has no apps chosen, which makes it a "
                                + "TRUST profile: while it is active (its schedule and "
                                + "place match), EVERYTHING stays unlocked — no app will "
                                + "ask for fingerprint, face, or password.\n\n"
                                + "A matching Wi-Fi name is not proof of a place — a "
                                + "different network can use the same name — so treat "
                                + "trusted places as a convenience, never as a security "
                                + "factor.\n\nEnable it only if that is exactly what you want.")
                        .setPositiveButton("Yes, enable trust profile", (d, w) -> doSave())
                        .setNegativeButton("Not yet", null)
                        .show();
                return;
            }
            doSave();
        });

        findViewById(R.id.btnProfileDelete).setOnClickListener(v -> {
            if (isNew && !existsInStorage()) {
                finish(); // never saved — nothing to delete
                return;
            }
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Delete this profile?")
                    .setMessage("“" + profile.name + "” will be removed. Your everyday "
                            + "protected list is not affected.")
                    .setPositiveButton("Delete", (d, w) -> {
                        List<Profiles.Profile> all = Profiles.list(this);
                        all.removeIf(p -> p.id == profile.id);
                        Profiles.save(this, all);
                        HistoryLog.record(this, "Profile change", "",
                                profile.name + " deleted");
                        finish();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
    }

    private void doSave() {
        persist();
        HistoryLog.record(this, "Profile change", "", profile.name + " saved");
        Toast.makeText(this, "Profile saved.", Toast.LENGTH_SHORT).show();
        finish();
    }

    private boolean existsInStorage() {
        for (Profiles.Profile p : Profiles.list(this)) {
            if (p.id == profile.id) return true;
        }
        return false;
    }

    private void persist() {
        List<Profiles.Profile> all = Profiles.list(this);
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id == profile.id) {
                all.set(i, profile);
                Profiles.save(this, all);
                return;
            }
        }
        all.add(profile);
        Profiles.save(this, all);
    }

    private void collectIntoProfile() {
        profile.name = nameInput.getText().toString().trim();
        if (!scheduleSwitch.isChecked()) {
            profile.startMin = 0;
            profile.endMin = 0; // start == end = all day, per the engine
        }
        int mask = 0;
        for (int i = 0; i < 7; i++) {
            if (dayBoxes[i].isChecked()) mask |= (1 << i);
        }
        profile.daysMask = mask;
        profile.ssids = splitLines(ssidInput.getText().toString());
        // btAddrs are maintained live by the checkbox list (buildBtList).
        // pkgs are maintained by the app picker via storage; reload so
        // this save doesn't overwrite them with a stale copy.
        for (Profiles.Profile p : Profiles.list(this)) {
            if (p.id == profile.id) {
                profile.pkgs = p.pkgs;
                break;
            }
        }
    }

    private Set<String> splitLines(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String line : raw.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Paired-device checkboxes: the label is the device name, the
     *  stored value is its address (what the engine matches on). */
    private void buildBtList() {
        btList.removeAllViews();
        Set<String> bonded = new LinkedHashSet<>();
        boolean permissionOk = Build.VERSION.SDK_INT < 31
                || ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
        if (permissionOk) {
            try {
                BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (adapter != null) {
                    for (BluetoothDevice d : adapter.getBondedDevices()) {
                        bonded.add(d.getAddress());
                        addBtRow(d.getName() != null ? d.getName() : d.getAddress(),
                                d.getAddress());
                    }
                }
            } catch (Exception ignored) {
            }
        }
        // Addresses saved earlier whose device isn't currently paired
        // still get a row, so they can be reviewed / removed.
        for (String addr : new ArrayList<>(profile.btAddrs)) {
            if (!bonded.contains(addr)) {
                addBtRow(addr + " (not currently paired)", addr);
            }
        }
        if (btList.getChildCount() == 0) {
            if (permissionOk) {
                btStatus.setOnClickListener(null);
                btStatus.setText("No paired Bluetooth devices found. Pair the device (car, watch…) in "
                        + "Android's Bluetooth settings first, then come back.");
            } else {
                // v1.3.1: just-in-time permission — tapping the status
                // asks for BLUETOOTH_CONNECT right here, at the moment
                // of trust configuration (it is never requested during
                // onboarding).
                btStatus.setText("Bluetooth permission isn't granted yet — tap here to "
                        + "allow it so paired devices can be listed.");
                btStatus.setOnClickListener(v -> {
                    if (Build.VERSION.SDK_INT >= 31) {
                        btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT);
                    }
                });
            }
        } else {
            btStatus.setOnClickListener(null);
            btStatus.setText("The profile is active while connected to any ticked device.");
        }
    }

    private void addBtRow(String label, String address) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        box.setChecked(profile.btAddrs.contains(address));
        box.setMinHeight((int) (44 * getResources().getDisplayMetrics().density));
        box.setOnCheckedChangeListener((bv, checked) -> {
            if (checked) {
                profile.btAddrs.add(address);
            } else {
                profile.btAddrs.remove(address);
            }
        });
        btList.addView(box);
    }

    private void pickTime(boolean start) {
        int minute = start ? profile.startMin : profile.endMin;
        new TimePickerDialog(this, (view, hour, min) -> {
            if (start) {
                profile.startMin = hour * 60 + min;
            } else {
                profile.endMin = hour * 60 + min;
            }
            if (!scheduleSwitch.isChecked()) {
                scheduleSwitch.setChecked(true);
            }
            refreshTimes();
        }, minute / 60, minute % 60, true).show();
    }

    private void refreshTimes() {
        startText.setText(String.format(Locale.US, "Starts %02d:%02d",
                profile.startMin / 60, profile.startMin % 60));
        endText.setText(String.format(Locale.US, "Ends %02d:%02d",
                profile.endMin / 60, profile.endMin % 60));
    }

    private void refreshAppsSummary() {
        appsSummary.setText(profile.pkgs.isEmpty()
                ? "No apps chosen — that makes this a TRUST profile: while it's active, "
                + "everything stays unlocked."
                : profile.pkgs.size() + " app(s) in this profile. While the profile is "
                + "active, this list replaces your everyday protected list.");
    }
}
