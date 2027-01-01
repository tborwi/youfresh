package io.github.tborwi.youfresh;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import androidx.annotation.Nullable;
import androidx.leanback.app.BackgroundManager;
import androidx.leanback.app.BrowseSupportFragment;
import androidx.leanback.widget.ArrayObjectAdapter;
import androidx.leanback.widget.ClassPresenterSelector;
import androidx.leanback.widget.FocusHighlight;
import androidx.leanback.widget.HeaderItem;
import androidx.leanback.widget.ListRow;
import androidx.leanback.widget.ListRowPresenter;
import androidx.leanback.widget.OnItemViewClickedListener;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Settings row on top, then Watch Later, Newest Videos (unwatched, last 48 hours), History,
 * then an "All Subscriptions" header with one row per channel, newest video on the left, rows
 * ordered by latest upload.
 */
public class MainFragment extends BrowseSupportFragment {
    private static final long STALE_MS = 15 * 60 * 1000;
    private static final int BLACK = 0xFF000000;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private ArrayObjectAdapter rows;
    private long loadedAt = 0;
    private final List<ArrayObjectAdapter> videoRows = new ArrayList<>(); // every row of video cards
    private static final long NEW_WINDOW_MS = 48L * 60 * 60 * 1000;
    private ArrayObjectAdapter newRow; // unwatched videos from the last 48 hours
    private final java.util.Set<String> autoLater = new java.util.HashSet<>(); // channels whose new videos go to Watch Later
    private ArrayObjectAdapter laterRow; // Watch Later (saved here first, then YouTube's)

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHeadersState(HEADERS_DISABLED);
        setHeadersTransitionOnBackEnabled(false);
        setBrandColor(BLACK);

        ListRowPresenter rp = new ListRowPresenter(FocusHighlight.ZOOM_FACTOR_MEDIUM, false);
        rp.setShadowEnabled(true);
        rp.setSelectEffectEnabled(false);
        ClassPresenterSelector ps = new ClassPresenterSelector();
        ps.addClassPresenter(ListRow.class, rp);
        ps.addClassPresenter(SectionHeaderRow.class, new SectionHeaderPresenter());
        rows = new ArrayObjectAdapter(ps);
        setAdapter(rows);

        setOnItemViewClickedListener((OnItemViewClickedListener) (ivh, item, rvh, row) -> {
            if (item instanceof Video) {
                setWatched((Video) item, true);
                play((Video) item);
            }
            else if (item == SettingsCardPresenter.ITEM)
                startActivity(new Intent(requireContext(), SettingsActivity.class));
        });
    }

    @Override
    public void onStart() {
        super.onStart();
        BackgroundManager bg = BackgroundManager.getInstance(requireActivity());
        if (!bg.isAttached()) bg.attach(requireActivity().getWindow());
        bg.setColor(BLACK);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!Api.configured()) {
            startActivity(new Intent(requireContext(), SetupActivity.class));
            return;
        }
        if (Api.dirty || System.currentTimeMillis() - loadedAt > STALE_MS) {
            Api.dirty = false;
            load();
        }
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        io.shutdownNow();
        super.onDestroy();
    }

    private void load() {
        io.execute(() -> {
            try {
                JSONObject feed = new JSONObject(Api.get("/feed.json", 20000));
                JSONArray chans = feed.getJSONArray("channels");
                JSONArray lists = feed.optJSONArray("lists"); // History / Watch Later (server 1.1+)
                JSONArray auto = feed.optJSONArray("autoLater");
                main.post(() -> {
                    autoLater.clear();
                    for (int i = 0; auto != null && i < auto.length(); i++) autoLater.add(auto.optString(i));
                });
                main.post(() -> render(chans, lists == null ? new JSONArray() : lists));
            } catch (Exception e) {
                main.post(() -> {
                    if (!isAdded()) return;
                    if (rows.size() == 0) renderSettingsOnly();
                    Toast.makeText(requireContext(),
                            "Couldn't reach your YouFresh server at " + Api.server() + ". Change it in Settings.",
                            Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private ListRow settingsRow() {
        ArrayObjectAdapter s = new ArrayObjectAdapter(new SettingsCardPresenter());
        s.add(SettingsCardPresenter.ITEM);
        return new ListRow(new HeaderItem(-1, ""), s);
    }

    private void renderSettingsOnly() {
        rows.clear();
        rows.add(settingsRow());
    }

    private static Video parse(JSONObject o, String channel) {
        Video v = new Video();
        v.id = o.optString("id");
        v.title = o.optString("title");
        v.published = o.optString("published");
        v.thumb = o.optString("thumb");
        v.thumbFallback = o.optString("thumbFallback");
        v.url = o.optString("url");
        v.channel = channel != null ? channel : o.optString("channel");
        v.duration = o.optInt("duration", 0);
        v.watched = o.optBoolean("watched", false);
        v.later = o.optBoolean("later", false);
        v.channelId = o.optString("channelId");
        return v;
    }

    private void render(JSONArray chans, JSONArray lists) {
        if (!isAdded()) return;
        rows.clear();
        rows.add(settingsRow());
        videoRows.clear();
        VideoCardPresenter.OnLongPress toggle = v -> videoMenu(v, false);
        VideoCardPresenter cp = new VideoCardPresenter(toggle);
        long cutoff = System.currentTimeMillis() - NEW_WINDOW_MS;
        List<Video> fresh = new ArrayList<>();
        List<ListRow> channelRows = new ArrayList<>();
        for (int i = 0; i < chans.length(); i++) {
            JSONObject c = chans.optJSONObject(i);
            if (c == null) continue;
            JSONArray vids = c.optJSONArray("videos");
            if (vids == null || vids.length() == 0) continue;
            String name = c.optString("title");
            ArrayObjectAdapter items = new ArrayObjectAdapter(cp);
            for (int j = 0; j < vids.length(); j++) {
                JSONObject o = vids.optJSONObject(j);
                if (o == null) continue;
                Video v = parse(o, name);
                v.channelId = c.optString("channelId");
                items.add(v);
                if (!v.watched && publishedMs(v.published) >= cutoff) fresh.add(v);
            }
            videoRows.add(items);
            String age = VideoCardPresenter.age(c.optString("latest"));
            channelRows.add(new ListRow(new HeaderItem(i, name + "  ·  " + age), items));
        }

        // Newest Videos: the same Video objects as the channel rows, so marking one updates both
        newRow = null;
        ListRow newListRow = null;
        List<ListRow> laterRows = new ArrayList<>(), historyRows = new ArrayList<>();
        if (!fresh.isEmpty()) {
            fresh.sort((a, b) -> b.published.compareTo(a.published));
            newRow = new ArrayObjectAdapter(new VideoCardPresenter(toggle, true));
            newRow.addAll(0, fresh);
            videoRows.add(newRow);
            newListRow = new ListRow(new HeaderItem(-2, "Newest Videos  ·  last 48 hours  ·  " + fresh.size() + " unwatched"), newRow);
        }

        // History and Watch Later, synced from YouTube by the server
        // History long-press: subscribe to the video's channel (or mark watched/unwatched)
        VideoCardPresenter historyCards = new VideoCardPresenter(v -> videoMenu(v, true), true, false);
        laterRow = null;
        VideoCardPresenter laterCards = new VideoCardPresenter(toggle, true);
        for (int i = 0; i < lists.length(); i++) {
            JSONObject l = lists.optJSONObject(i);
            JSONArray vids = l == null ? null : l.optJSONArray("videos");
            if (vids == null || vids.length() == 0) continue;
            boolean history = "history".equals(l.optString("key"));
            ArrayObjectAdapter items = new ArrayObjectAdapter(history ? historyCards : laterCards);
            for (int j = 0; j < vids.length(); j++) {
                JSONObject o = vids.optJSONObject(j);
                if (o != null) items.add(parse(o, null));
            }
            videoRows.add(items);
            if (!history && laterRow == null) laterRow = items;
            String title = l.optString("title", history ? "History" : "Watch Later");
            String note = history ? "most recent first" : vids.length() + " videos";
            String synced = VideoCardPresenter.age(l.optString("updated"));
            (history ? historyRows : laterRows).add(new ListRow(new HeaderItem(-3 - i, title + "  ·  " + note
                    + (synced.isEmpty() ? "" : "  ·  synced " + synced)), items));
        }
        // order: Watch Later, Newest Videos, History
        for (ListRow lr : laterRows) rows.add(lr);
        if (newListRow != null) rows.add(newListRow);
        for (ListRow lr : historyRows) rows.add(lr);

        if (!channelRows.isEmpty()) {
            rows.add(new SectionHeaderRow("All Subscriptions"));
            rows.addAll(rows.size(), channelRows);
        }
        loadedAt = System.currentTimeMillis();
        if (chans.length() == 0) {
            Toast.makeText(requireContext(), "No channels yet. Open " + Api.server()
                    + " in a web browser to add them, or drop your Google Takeout zip in the server's takeout folder.",
                    Toast.LENGTH_LONG).show();
        }
        // land on the first video row (Watch Later, usually), Settings just above
        for (int i = 1; i < rows.size(); i++) {
            if (rows.get(i) instanceof ListRow) {
                setSelectedPosition(i, false);
                break;
            }
        }
    }

    /** Long-press on any card: watched toggle, Watch Later, and (History) subscribe. */
    private void videoMenu(Video v, boolean history) {
        List<String> opts = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        opts.add(v.watched ? "Mark unwatched" : "Mark watched");
        acts.add(() -> {
            setWatched(v, !v.watched);
            Toast.makeText(requireContext(), v.watched ? "Marked watched" : "Marked unwatched", Toast.LENGTH_SHORT).show();
        });
        opts.add(v.later ? "Remove from Watch Later" : "Watch later");
        acts.add(() -> setLater(v, !v.later));
        if (v.channelId != null && !v.channelId.isEmpty()) {
            String who = v.channel == null || v.channel.isEmpty() ? "this channel" : v.channel;
            boolean on = autoLater.contains(v.channelId);
            opts.add(on ? "Stop auto-adding " + who + " to Watch Later" : "Auto-add new " + who + " videos to Watch Later");
            acts.add(() -> setAutoLater(v, !on));
        }
        if (history) {
            String who = v.channel == null || v.channel.isEmpty() ? "this channel" : v.channel;
            opts.add("Subscribe to " + who);
            acts.add(() -> subscribe(v));
        }
        new android.app.AlertDialog.Builder(requireContext(), android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(v.title)
                .setItems(opts.toArray(new String[0]), (d, which) -> acts.get(which).run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Adds the video's channel to YouFresh so its future videos get their own row. */
    private void subscribe(Video v) {
        android.content.Context app = requireContext().getApplicationContext();
        Toast.makeText(app, "Subscribing…", Toast.LENGTH_SHORT).show();
        String id = v.id;
        io.execute(() -> {
            String msg;
            try {
                JSONObject r = new JSONObject(Api.post("/api/subscribe/" + id, "{}"));
                String name = r.optString("title", "the channel");
                if (r.optBoolean("already")) msg = "Already subscribed to " + name;
                else {
                    msg = (r.optBoolean("resumed") ? "Resumed " : "Subscribed to ") + name
                            + ". Its row appears after the next refresh (about a minute).";
                    main.postDelayed(() -> { if (isAdded()) load(); }, 60000);
                }
            } catch (Exception e) {
                String err = e.getMessage() == null ? "" : e.getMessage();
                msg = err.contains("Couldn't") ? "Couldn't subscribe: channel not found" : "Couldn't subscribe: server unreachable";
            }
            String m = msg;
            main.post(() -> Toast.makeText(app, m, Toast.LENGTH_LONG).show());
        });
    }

    /** Every new video from this channel lands in Watch Later automatically (server-side). */
    private void setAutoLater(Video v, boolean on) {
        String who = v.channel == null || v.channel.isEmpty() ? "this channel" : v.channel;
        if (on) autoLater.add(v.channelId); else autoLater.remove(v.channelId);
        Toast.makeText(requireContext(), on ? "New " + who + " videos will be added to Watch Later"
                : "Stopped auto-adding " + who, Toast.LENGTH_LONG).show();
        String cid = v.channelId, b;
        try {
            b = new JSONObject().put("auto", on).put("title", v.channel == null ? "" : v.channel).toString();
        } catch (Exception e) {
            b = "{\"auto\":" + on + "}";
        }
        String body = b;
        io.execute(() -> {
            try {
                Api.post("/api/autolater/" + cid, body);
            } catch (Exception e) {
                main.post(() -> Toast.makeText(requireContext().getApplicationContext(),
                        "Couldn't save: server unreachable", Toast.LENGTH_LONG).show());
            }
        });
    }

    /** Every card of this video, in every row. */
    private List<Video> copies(String id) {
        List<Video> out = new ArrayList<>();
        for (ArrayObjectAdapter a : videoRows)
            for (int i = 0; i < a.size(); i++)
                if (a.get(i) instanceof Video && ((Video) a.get(i)).id.equals(id)) out.add((Video) a.get(i));
        return out;
    }

    private static void removeFrom(ArrayObjectAdapter a, String id) {
        if (a == null) return;
        for (int j = a.size() - 1; j >= 0; j--)
            if (a.get(j) instanceof Video && ((Video) a.get(j)).id.equals(id)) a.removeItems(j, 1);
    }

    /** Save to / remove from Watch Later (the row under History), then tell the server. */
    private void setLater(Video v, boolean on) {
        for (Video c : copies(v.id)) c.later = on;
        v.later = on;
        boolean reload = false;
        if (on) {
            if (laterRow == null) reload = true; // no Watch Later row yet: rebuild once the server has it
            else {
                removeFrom(laterRow, v.id);
                laterRow.add(0, v);
            }
        } else removeFrom(laterRow, v.id);
        Toast.makeText(requireContext(), on ? "Added to Watch Later" : "Removed from Watch Later", Toast.LENGTH_SHORT).show();
        String id = v.id;
        String body;
        try {
            body = new JSONObject().put("later", on).put("title", v.title == null ? "" : v.title)
                    .put("channel", v.channel == null ? "" : v.channel).toString();
        } catch (Exception e) {
            body = "{\"later\":" + on + "}";
        }
        String b = body;
        boolean r = reload;
        io.execute(() -> {
            try {
                Api.post("/api/later/" + id, b);
                if (r) main.post(() -> { if (isAdded()) load(); });
            } catch (Exception e) {
                main.post(() -> Toast.makeText(requireContext().getApplicationContext(),
                        "Couldn't save Watch Later: server unreachable", Toast.LENGTH_LONG).show());
            }
        });
    }

    /** Update the card right away, then tell the server so other TVs see it too. */
    private void setWatched(Video v, boolean on) {
        // the same video can be in several rows (its channel, Newest, History, Watch Later)
        for (ArrayObjectAdapter a : videoRows) {
            for (int i = 0; i < a.size(); i++) {
                Object o = a.get(i);
                if (o instanceof Video && ((Video) o).id.equals(v.id)) {
                    ((Video) o).watched = on;
                    a.notifyArrayItemRangeChanged(i, 1);
                }
            }
        }
        v.watched = on;
        if (on && newRow != null) {
            for (int j = newRow.size() - 1; j >= 0; j--) { // watched videos leave Newest Videos
                if (((Video) newRow.get(j)).id.equals(v.id)) newRow.removeItems(j, 1);
            }
        }
        if (on && v.later) { // the server drops watched videos from the saved Watch Later list
            for (Video c : copies(v.id)) c.later = false;
            v.later = false;
            removeFrom(laterRow, v.id);
        }
        String id = v.id;
        io.execute(() -> {
            try {
                Api.post("/api/watched/" + id, "{\"watched\":" + on + "}");
            } catch (Exception ignored) {
                // stays marked on this TV until the next reload
            }
        });
    }

    private static long publishedMs(String iso) {
        try {
            return OffsetDateTime.parse(iso).toInstant().toEpochMilli();
        } catch (Exception e) {
            return 0;
        }
    }

    private void play(Video v) {
        Uri uri = Uri.parse("https://www.youtube.com/watch?v=" + v.id);
        Intent yt = new Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.youtube.tv");
        try {
            startActivity(yt);
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (ActivityNotFoundException e2) {
                Toast.makeText(requireContext(), "YouTube app not found", Toast.LENGTH_LONG).show();
            }
        }
    }
}
