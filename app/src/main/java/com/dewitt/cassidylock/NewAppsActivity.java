package com.dewitt.cassidylock;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Lock-newly-installed-apps decisions (v1.3.0): every app installed
 * while the "ask about new apps" option is on waits here until the
 * owner decides. "Protect it" adds it to the protected list; "Not now"
 * dismisses it from the queue (it can still be protected later from
 * the normal app list). Entries for apps that were uninstalled in the
 * meantime are pruned on load.
 */
public class NewAppsActivity extends AppCompatActivity {

    private Adapter adapter;
    private TextView emptyText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_new_apps);
        SystemBarInsets.applyToContentRoot(this);

        RecyclerView list = findViewById(R.id.newAppsList);
        emptyText = findViewById(R.id.newAppsEmpty);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new Adapter();
        list.setAdapter(adapter);
        adapter.reload();
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {

        private final List<String> packages = new ArrayList<>();

        void reload() {
            packages.clear();
            PackageManager pm = getPackageManager();
            for (String pkg : Prefs.pendingNewApps(NewAppsActivity.this)) {
                try {
                    pm.getApplicationInfo(pkg, 0);
                    packages.add(pkg);
                } catch (Exception ignored) {
                    // Uninstalled since: drop from the queue for good.
                    Prefs.removePendingNewApp(NewAppsActivity.this, pkg);
                }
            }
            Collections.sort(packages, (a, b) -> label(a).compareToIgnoreCase(label(b)));
            emptyText.setVisibility(packages.isEmpty() ? View.VISIBLE : View.GONE);
            notifyDataSetChanged();
        }

        private String label(String pkg) {
            try {
                PackageManager pm = getPackageManager();
                ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
                return pm.getApplicationLabel(info).toString();
            } catch (Exception e) {
                return pkg;
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_new_app, parent, false);
            return new Holder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            String pkg = packages.get(position);
            holder.name.setText(label(pkg));
            holder.pkg.setText(pkg);
            try {
                Drawable icon = getPackageManager().getApplicationIcon(pkg);
                holder.icon.setImageDrawable(icon);
            } catch (Exception e) {
                holder.icon.setImageDrawable(null);
            }
            holder.protect.setOnClickListener(v -> {
                Prefs.setProtected(NewAppsActivity.this, pkg, true);
                Prefs.removePendingNewApp(NewAppsActivity.this, pkg);
                reload();
            });
            holder.dismiss.setOnClickListener(v -> {
                Prefs.removePendingNewApp(NewAppsActivity.this, pkg);
                reload();
            });
        }

        @Override
        public int getItemCount() {
            return packages.size();
        }

        class Holder extends RecyclerView.ViewHolder {
            final ImageView icon;
            final TextView name;
            final TextView pkg;
            final MaterialButton protect;
            final MaterialButton dismiss;

            Holder(@NonNull View itemView) {
                super(itemView);
                icon = itemView.findViewById(R.id.newAppIcon);
                name = itemView.findViewById(R.id.newAppName);
                pkg = itemView.findViewById(R.id.newAppPackage);
                protect = itemView.findViewById(R.id.btnNewAppProtect);
                dismiss = itemView.findViewById(R.id.btnNewAppDismiss);
            }
        }
    }
}
