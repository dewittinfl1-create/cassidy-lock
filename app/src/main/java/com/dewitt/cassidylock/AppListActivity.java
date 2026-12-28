package com.dewitt.cassidylock;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Pick which installed, launchable apps Cassidy Lock protects.
 *
 * v1.3.0 modes (EXTRA_MODE): the default PROTECT mode edits the everyday
 * protected list (Prefs) and shows each protected app's lock-method chip
 * (tap to cycle Default → Biometric → Password → Two-step); EXCLUDE
 * mode edits the trigger-exclusion list — apps that never raise a lock
 * prompt even when protected; PROFILE mode edits one lock profile's
 * app set. In every mode, changes save as you tap.
 */
public class AppListActivity extends AppCompatActivity {

    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_PROFILE_ID = "profile_id";
    public static final String MODE_PROTECT = "protect";
    public static final String MODE_EXCLUDE = "exclude";
    public static final String MODE_PROFILE = "profile";

    private static final class AppEntry {
        final String label;
        final String pkg;
        final Drawable icon;

        AppEntry(String label, String pkg, Drawable icon) {
            this.label = label;
            this.pkg = pkg;
            this.icon = icon;
        }
    }

    private String mode = MODE_PROTECT;
    private long profileId = -1;
    private AppAdapter adapter;

    /** The profile being edited in PROFILE mode, or null. Profiles are
     *  stored as one list (Profiles.list/save), so edits load the list,
     *  mutate the matching profile, and save the list back. */
    private Profiles.Profile findProfile() {
        if (profileId < 0) return null;
        for (Profiles.Profile p : Profiles.list(this)) {
            if (p.id == profileId) return p;
        }
        return null;
    }

    private void saveProfile(Profiles.Profile target) {
        java.util.List<Profiles.Profile> all = Profiles.list(this);
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id == target.id) {
                all.set(i, target);
                Profiles.save(this, all);
                return;
            }
        }
        all.add(target);
        Profiles.save(this, all);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_app_list);
        SystemBarInsets.applyToContentRoot(this);

        mode = getIntent().getStringExtra(EXTRA_MODE);
        if (mode == null) mode = MODE_PROTECT;
        profileId = getIntent().getLongExtra(EXTRA_PROFILE_ID, -1);

        TextView title = findViewById(R.id.appListTitle);
        TextView subtitle = findViewById(R.id.appListSubtitle);
        switch (mode) {
            case MODE_EXCLUDE:
                title.setText("Never lock these apps");
                subtitle.setText("Ticked apps never raise a lock prompt, even if they are "
                        + "protected or in a profile. Changes save as you tap.");
                break;
            case MODE_PROFILE: {
                Profiles.Profile p = findProfile();
                title.setText("Profile apps" + (p != null ? ": " + p.name : ""));
                subtitle.setText("Tick the apps this profile protects while it is active. "
                        + "Changes save as you tap.");
                break;
            }
            default:
                title.setText("Choose apps to protect");
                subtitle.setText("Tick the apps this locker should protect. On a protected "
                        + "app, the small button cycles its unlock method: Default, Biometric, "
                        + "Password, Two-step. Changes save as you tap.");
                break;
        }

        List<AppEntry> apps = loadLaunchableApps();
        ListView list = findViewById(R.id.appList);
        adapter = new AppAdapter(apps);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            AppEntry entry = apps.get(position);
            setChecked(entry.pkg, !isChecked(entry.pkg));
            adapter.notifyDataSetChanged();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v1.2: if the app-self gate expired while this screen was in the
        // background, bounce to MainActivity, which re-runs the gate.
        if (PasswordManager.hasPassword(this) && !AppGate.isAuthenticated(this)) {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
        }
    }

    private boolean isChecked(String pkg) {
        switch (mode) {
            case MODE_EXCLUDE:
                return Prefs.isExcluded(this, pkg);
            case MODE_PROFILE: {
                Profiles.Profile p = findProfile();
                return p != null && p.pkgs.contains(pkg);
            }
            default:
                return Prefs.isProtected(this, pkg);
        }
    }

    private void setChecked(String pkg, boolean checked) {
        switch (mode) {
            case MODE_EXCLUDE:
                Prefs.setExcluded(this, pkg, checked);
                break;
            case MODE_PROFILE: {
                Profiles.Profile p = findProfile();
                if (p != null) {
                    if (checked) {
                        p.pkgs.add(pkg);
                    } else {
                        p.pkgs.remove(pkg);
                    }
                    saveProfile(p);
                }
                break;
            }
            default:
                Prefs.setProtected(this, pkg, checked);
                break;
        }
    }

    private List<AppEntry> loadLaunchableApps() {
        PackageManager pm = getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(query, 0);
        List<AppEntry> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        for (ResolveInfo ri : resolved) {
            String pkg = ri.activityInfo.packageName;
            // Never list ourselves (locking Cassidy Lock itself would deadlock the admin),
            // and de-dupe multi-activity apps.
            if (pkg.equals(getPackageName()) || !seen.add(pkg)) continue;
            CharSequence label = ri.loadLabel(pm);
            out.add(new AppEntry(label == null ? pkg : label.toString(), pkg, ri.loadIcon(pm)));
        }
        Collator collator = Collator.getInstance();
        Collections.sort(out, (a, b) -> collator.compare(a.label, b.label));
        if (BuildConfig.PERSONAL_EDITION) {
            // Personal edition only: float well-known AI/chat apps to the top of the
            // picker as first-run suggestions (they are what this edition's owner
            // protects first). Purely a sort order — the list is still every
            // launchable app on the phone, and nothing is pre-selected.
            List<String> suggested = List.of(Prefs.MUSE_PACKAGE,
                    "com.openai.chatgpt", "com.anthropic.claude");
            out.sort((a, b) -> {
                int ra = suggested.contains(a.pkg) ? 0 : 1;
                int rb = suggested.contains(b.pkg) ? 0 : 1;
                if (ra != rb) return Integer.compare(ra, rb);
                return collator.compare(a.label, b.label);
            });
        }
        return out;
    }

    private final class AppAdapter extends BaseAdapter {
        private final List<AppEntry> apps;

        AppAdapter(List<AppEntry> apps) {
            this.apps = apps;
        }

        @Override public int getCount() { return apps.size(); }
        @Override public Object getItem(int position) { return apps.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = LayoutInflater.from(AppListActivity.this)
                        .inflate(R.layout.item_app, parent, false);
            }
            AppEntry entry = apps.get(position);
            ((ImageView) view.findViewById(R.id.appIcon)).setImageDrawable(entry.icon);
            ((TextView) view.findViewById(R.id.appLabel)).setText(entry.label);
            CheckBox check = view.findViewById(R.id.appCheck);
            check.setOnCheckedChangeListener(null);
            check.setChecked(isChecked(entry.pkg));
            check.setOnCheckedChangeListener((buttonView, isChecked) ->
                    setChecked(entry.pkg, isChecked));

            // v1.3.0: per-app lock-method chip — PROTECT mode only, and
            // only while the app is actually protected. The chip shows
            // the RAW override (Default = no override set); tapping
            // cycles Default → Biometric → Password → Two-step.
            MaterialButton method = view.findViewById(R.id.appMethod);
            if (MODE_PROTECT.equals(mode) && Prefs.isProtected(AppListActivity.this, entry.pkg)) {
                method.setVisibility(View.VISIBLE);
                method.setText(methodLabel(rawOverride(entry.pkg)));
                method.setOnClickListener(v -> {
                    Integer current = rawOverride(entry.pkg);
                    Integer next;
                    if (current == null) {
                        next = Prefs.METHOD_BIOMETRIC;
                    } else if (current == Prefs.METHOD_BIOMETRIC) {
                        next = Prefs.METHOD_PASSWORD;
                    } else if (current == Prefs.METHOD_PASSWORD) {
                        next = Prefs.METHOD_TWO_STEP;
                    } else {
                        next = null; // back to Default
                    }
                    Prefs.setLockMethod(AppListActivity.this, entry.pkg, next);
                    notifyDataSetChanged();
                });
            } else {
                method.setVisibility(View.GONE);
                method.setOnClickListener(null);
            }
            return view;
        }

        /** The package's raw method override from Prefs' "pkg|method"
         *  entry set, or null when it follows the default method. */
        private Integer rawOverride(String pkg) {
            for (String e : Prefs.appMethodOverrides(AppListActivity.this)) {
                int sep = e.lastIndexOf('|');
                if (sep > 0 && e.substring(0, sep).equals(pkg)) {
                    try {
                        return Integer.parseInt(e.substring(sep + 1));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            return null;
        }

        private String methodLabel(Integer method) {
            if (method == null) return "Default";
            switch (method) {
                case Prefs.METHOD_BIOMETRIC:
                    // v1.3.2 (Dot Round 9 fallback ruling): the name
                    // must disclose the password fallback.
                    return "Biometric (fallback)";
                case Prefs.METHOD_PASSWORD:
                    return "Password";
                case Prefs.METHOD_TWO_STEP:
                    return "Two-step";
                default:
                    return "Default";
            }
        }
    }
}
