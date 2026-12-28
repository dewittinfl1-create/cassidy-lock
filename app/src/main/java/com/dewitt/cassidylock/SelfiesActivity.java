package com.dewitt.cassidylock;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Intruder selfie gallery (v1.3.0): the front-camera photos taken at
 * failed unlock attempts, newest first. Photos live only in the app's
 * private storage (SelfieStore) and are shown only here, behind the
 * app gate. Tap one to delete it; "Delete all" clears the set.
 */
public class SelfiesActivity extends AppCompatActivity {

    private Adapter adapter;
    private TextView emptyText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_selfies);
        SystemBarInsets.applyToContentRoot(this);

        RecyclerView list = findViewById(R.id.selfieList);
        emptyText = findViewById(R.id.selfieEmpty);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new Adapter();
        list.setAdapter(adapter);

        findViewById(R.id.btnSelfiesClear).setOnClickListener(v -> {
            if (adapter.files.isEmpty()) return;
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Delete all intruder selfies?")
                    .setMessage("This permanently deletes every saved failed-attempt photo.")
                    .setPositiveButton("Delete all", (d, w) -> {
                        SelfieStore.deleteAll(this);
                        adapter.reload();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
        adapter.reload();
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {

        private final List<File> files = new ArrayList<>();

        void reload() {
            files.clear();
            files.addAll(SelfieStore.list(SelfiesActivity.this));
            emptyText.setVisibility(files.isEmpty() ? View.VISIBLE : View.GONE);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_selfie, parent, false);
            return new Holder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            File file = files.get(position);
            Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
            holder.image.setImageBitmap(bitmap);
            String when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(new Date(file.lastModified()));
            holder.caption.setText(when + " — failed unlock attempt");
            holder.itemView.setOnClickListener(v ->
                    new MaterialAlertDialogBuilder(SelfiesActivity.this)
                            .setTitle("Delete this photo?")
                            .setMessage(when)
                            .setPositiveButton("Delete", (d, w) -> {
                                //noinspection ResultOfMethodCallIgnored
                                file.delete();
                                reload();
                            })
                            .setNegativeButton("Keep", null)
                            .show());
        }

        @Override
        public int getItemCount() {
            return files.size();
        }

        class Holder extends RecyclerView.ViewHolder {
            final ImageView image;
            final TextView caption;

            Holder(@NonNull View itemView) {
                super(itemView);
                image = itemView.findViewById(R.id.selfieImage);
                caption = itemView.findViewById(R.id.selfieCaption);
            }
        }
    }
}
