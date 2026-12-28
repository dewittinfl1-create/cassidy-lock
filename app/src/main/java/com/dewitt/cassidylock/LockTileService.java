package com.dewitt.cassidylock;

import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * "Lock all now" Quick Settings tile (v1.3.0): one swipe-down tap locks
 * every protected app immediately (and invalidates Cassidy Lock's own
 * admin gate), without opening the app. The tile also pokes the watcher
 * so a protected app currently in the foreground is re-gated at once;
 * the Session.lock() itself happens in this process either way, so the
 * lock is real even if the watcher isn't running.
 */
public class LockTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        refreshTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        // v1.3.1: Lock-all-now also overrides an active trust profile
        // for 15 minutes (see Profiles.noteLockAllNow).
        Profiles.noteLockAllNow(this);
        Session.lock();
        AppGate.invalidate(this);
        HistoryLog.record(this, HistoryLog.LOCK_ALL, "", "Quick Settings tile");
        try {
            Intent poke = new Intent(this, LockWatchService.class);
            poke.setAction(LockWatchService.ACTION_LOCK_NOW);
            startService(poke);
        } catch (Exception ignored) {
            // Watcher not running: the in-process lock above already
            // took effect; the watcher re-gates when it next runs.
        }
        refreshTile();
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean on = Prefs.protectionEnabled(this);
        tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel("Lock all now");
        tile.setContentDescription("Lock all protected apps now");
        tile.updateTile();
    }
}
