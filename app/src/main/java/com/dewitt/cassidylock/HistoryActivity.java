package com.dewitt.cassidylock;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * Unlock history (v1.3.0): the on-device event log from HistoryLog —
 * unlocks, failed attempts, lock-alls, profile changes, recovery use,
 * selfie captures — newest first, capped at 100 entries, displayed as
 * the preformatted rows HistoryLog.entries produces. Nothing here
 * leaves the phone. "Clear history" empties it.
 */
public class HistoryActivity extends AppCompatActivity {

    private Adapter adapter;
    private TextView emptyText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_history);
        SystemBarInsets.applyToContentRoot(this);

        RecyclerView list = findViewById(R.id.historyList);
        emptyText = findViewById(R.id.historyEmpty);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new Adapter();
        list.setAdapter(adapter);

        findViewById(R.id.btnHistoryClear).setOnClickListener(v -> {
            if (adapter.entries.isEmpty()) return;
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Clear unlock history?")
                    .setMessage("This permanently deletes the on-device event log.")
                    .setPositiveButton("Clear", (d, w) -> {
                        HistoryLog.clear(this);
                        adapter.reload();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
        adapter.reload();
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {

        private final List<String> entries = new ArrayList<>();

        void reload() {
            entries.clear();
            entries.addAll(HistoryLog.entries(HistoryActivity.this));
            emptyText.setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_history, parent, false);
            return new Holder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            holder.text.setText(entries.get(position));
        }

        @Override
        public int getItemCount() {
            return entries.size();
        }

        class Holder extends RecyclerView.ViewHolder {
            final TextView text;

            Holder(@NonNull View itemView) {
                super(itemView);
                text = itemView.findViewById(R.id.historyText);
            }
        }
    }
}
