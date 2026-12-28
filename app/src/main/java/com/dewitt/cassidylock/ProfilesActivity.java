package com.dewitt.cassidylock;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.switchmaterial.SwitchMaterial;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lock profiles list (v1.3.0): each profile is either a LOCK profile
 * (its own app set, active on a schedule and/or at a place) or a TRUST
 * profile (empty app set — everything unlocks while its schedule/place
 * matches, e.g. "Home evenings"). Tap a profile to edit it; the switch
 * enables or disables it without deleting it. The explainer at the top
 * states the evaluation rules exactly as Profiles.evaluate implements
 * them.
 */
public class ProfilesActivity extends AppCompatActivity {

    private Adapter adapter;
    private TextView emptyText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_profiles);
        SystemBarInsets.applyToContentRoot(this);

        RecyclerView list = findViewById(R.id.profileList);
        emptyText = findViewById(R.id.profileEmpty);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new Adapter();
        list.setAdapter(adapter);

        findViewById(R.id.btnProfileAdd).setOnClickListener(v ->
                startActivity(new Intent(this, ProfileEditActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        adapter.reload();
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {

        private final List<Profiles.Profile> profiles = new ArrayList<>();

        void reload() {
            profiles.clear();
            profiles.addAll(Profiles.list(ProfilesActivity.this));
            emptyText.setVisibility(profiles.isEmpty() ? View.VISIBLE : View.GONE);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_profile, parent, false);
            return new Holder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            Profiles.Profile p = profiles.get(position);
            holder.name.setText(p.name);
            holder.summary.setText(summarize(p));
            holder.enabled.setOnCheckedChangeListener(null);
            holder.enabled.setChecked(p.enabled);
            holder.enabled.setOnCheckedChangeListener((bv, checked) -> {
                p.enabled = checked;
                Profiles.save(ProfilesActivity.this, profiles);
                HistoryLog.record(ProfilesActivity.this, "Profile change", "",
                        p.name + (checked ? " enabled" : " disabled"));
            });
            holder.itemView.setOnClickListener(v -> {
                Intent intent = new Intent(ProfilesActivity.this, ProfileEditActivity.class);
                intent.putExtra(ProfileEditActivity.EXTRA_PROFILE_ID, p.id);
                startActivity(intent);
            });
        }

        private String summarize(Profiles.Profile p) {
            StringBuilder sb = new StringBuilder();
            sb.append(p.isTrust()
                    ? "Trust profile — everything unlocks while active"
                    : "Lock profile — " + p.pkgs.size() + " app(s)");
            if (p.startMin != p.endMin) {
                sb.append(String.format(Locale.US, " · %02d:%02d–%02d:%02d",
                        p.startMin / 60, p.startMin % 60,
                        p.endMin / 60, p.endMin % 60));
            } else {
                sb.append(" · all day");
            }
            if (!p.ssids.isEmpty()) {
                sb.append(" · Wi-Fi: ").append(String.join(", ", p.ssids));
            }
            if (!p.btAddrs.isEmpty()) {
                sb.append(" · Bluetooth: ").append(p.btAddrs.size()).append(" device(s)");
            }
            return sb.toString();
        }

        @Override
        public int getItemCount() {
            return profiles.size();
        }

        class Holder extends RecyclerView.ViewHolder {
            final TextView name;
            final TextView summary;
            final SwitchMaterial enabled;

            Holder(@NonNull View itemView) {
                super(itemView);
                name = itemView.findViewById(R.id.profileName);
                summary = itemView.findViewById(R.id.profileSummary);
                enabled = itemView.findViewById(R.id.profileEnabled);
            }
        }
    }
}
