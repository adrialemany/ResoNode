package dev.adrialemany.resonode;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;

import java.io.File;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

public class PlaylistAdapter extends RecyclerView.Adapter<PlaylistAdapter.ViewHolder> {

    public static final int MODE_PRIVATE = 0;
    public static final int MODE_PUBLIC = 1;
    public static final int MODE_VAULT = 2;
    public static final int MODE_SHARED = 3;
    public static final int MODE_SEARCH = MODE_VAULT;

    private String playingSongPath = "";
    private boolean isPlaying = false;

    public int getMode() {
        return mode;
    }

    private final Context context;
    private final List<MusicItem> items;
    private int mode;
    private String currentUsername;
    private String currentPath = "";

    private final OnItemClickListener listener;
    private final OnItemMenuClickListener menuListener;

    private OfflineDB offlineDB;

    private int iconColor = 0xFFF2B327;

    private final List<MusicItem> selectedItems = new ArrayList<>();
    private OnSelectionChangedListener selectionListener;
    private boolean isSelectionActive = false;
    private boolean queueEnabled = false;
    public void setQueueEnabled(boolean enabled) { this.queueEnabled = enabled; }

    public interface OnItemClickListener { void onItemClick(MusicItem item); }
    public interface OnItemMenuClickListener { void onMenuClick(MusicItem item, String action); }
    public interface OnSelectionChangedListener { void onSelectionChanged(int count); }

    public PlaylistAdapter(Context context, List<MusicItem> items, int initialMode,
                           OnItemClickListener listener, OnItemMenuClickListener menuListener) {
        this.context = context;
        this.items = items;
        this.mode = initialMode;
        this.listener = listener;
        this.menuListener = menuListener;
        this.isSelectionActive = false;

        this.offlineDB = new OfflineDB(context);
        SessionManager session = new SessionManager(context);
        this.currentUsername = session.getUsername();
    }

    public void setMode(int newMode) {
        this.mode = newMode;
        this.selectedItems.clear();
        this.isSelectionActive = false;
        notifyDataSetChanged();
    }

    public void setPlayingState(String path, boolean playing) {
        this.playingSongPath = (path != null) ? path : "";
        this.isPlaying = playing;
        notifyDataSetChanged();
    }

    public void setIconColor(int color) {
        this.iconColor = color;
        notifyDataSetChanged();
    }

    public void setCurrentPath(String path) {
        this.currentPath = path;
    }

    public void setSelectionMode(boolean enabled) {
        this.isSelectionActive = enabled;
        if (!enabled) {
            selectedItems.clear();
            if (selectionListener != null) selectionListener.onSelectionChanged(0);
        }
        notifyDataSetChanged();
    }

    public List<MusicItem> getSelectedItems() { return selectedItems; }
    public void setOnSelectionChangedListener(OnSelectionChangedListener l) { this.selectionListener = l; }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_music, parent, false);
        return new ViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        final MusicItem item = items.get(position);

        String rawName = item.getName();
        if (rawName.equals("General") || rawName.equals("Playlists Públiques")) rawName = context.getString(R.string.label_public_playlists_display);
        String displayName = item.isFolder() ? rawName : rawName.replace(".mp3", "").replace(".MP3", "").replaceAll("^(\\d+[\\s_\\-]*)+", "");
        holder.tvName.setText(displayName);

        String infoText = "";
        if (item.isFolder()) infoText = (mode == MODE_VAULT) ? (currentPath.isEmpty() ? context.getString(R.string.label_type_artist) : context.getString(R.string.label_type_album)) : context.getString(R.string.label_type_playlist);
        else infoText = (item.getArtist() != null && !item.getArtist().isEmpty() && !item.getArtist().equals("ResoNode")) ? item.getArtist() : context.getString(R.string.label_type_song);
        holder.tvArtist.setText(infoText);

        File backupCover = null;
        File offlineDir = context.getDir("offline_music", Context.MODE_PRIVATE);
        String coverNameTarget = item.isFolder() ? item.getName() : currentPath;
        if (!coverNameTarget.isEmpty()) {
            String safeName = "cover_" + coverNameTarget.replaceAll("[^a-zA-Z0-9.-]", "_") + ".jpg";
            File f = new File(offlineDir, safeName);
            if (f.exists()) backupCover = f;
        }

        holder.ivIcon.setVisibility(View.VISIBLE);
        holder.tvIcon.setVisibility(View.GONE);

        if (item.getPath().startsWith("content://")) {
            byte[] embeddedArt = getEmbeddedArt(item.getPath());
            if (embeddedArt != null) {
                Glide.with(context)
                        .load(embeddedArt)
                        .placeholder(R.mipmap.ic_launcher)
                        .into(holder.ivIcon);
            } else {
                String playlistCoverUrl = null;
                if (!currentPath.isEmpty()) {
                    try {
                        playlistCoverUrl = Config.SERVER_URL + "/cover?username=" + currentUsername + "&path=" + URLEncoder.encode(currentPath, "UTF-8");
                    } catch (Exception e) {}
                }
                Glide.with(context)
                        .load(playlistCoverUrl)
                        .diskCacheStrategy(DiskCacheStrategy.ALL)
                        .error(Glide.with(context).load(backupCover))
                        .placeholder(R.mipmap.ic_launcher)
                        .into(holder.ivIcon);
            }
        } else {
            String onlineUrlToTry = null;
            if (item.getPath().startsWith("/")) {
                String originalServerPath = offlineDB.getServerPathForLocalFile(item.getPath());
                if (originalServerPath != null) {
                    try {
                        onlineUrlToTry = Config.SERVER_URL + "/cover?username=" + currentUsername + "&path=" + URLEncoder.encode(originalServerPath, "UTF-8");
                    } catch (Exception e) {}
                }
            } else {
                try {
                    onlineUrlToTry = Config.SERVER_URL + "/cover?username=" + currentUsername + "&path=" + URLEncoder.encode(item.getPath(), "UTF-8");
                } catch (Exception e) {}
            }

            if (onlineUrlToTry != null) {
                Glide.with(context)
                        .load(onlineUrlToTry)
                        .diskCacheStrategy(DiskCacheStrategy.ALL)
                        .error(Glide.with(context).load(backupCover))
                        .placeholder(R.mipmap.ic_launcher)
                        .into(holder.ivIcon);
            } else if (backupCover != null) {
                Glide.with(context).load(backupCover).circleCrop().into(holder.ivIcon);
            } else {
                holder.ivIcon.setVisibility(View.GONE);
                holder.tvIcon.setVisibility(View.VISIBLE);
                String emoji = item.isFolder() ? (mode == MODE_VAULT && !item.getPath().contains("/") ? "👤" : "💿") : "🎵";
                if (item.isFolder() && mode != MODE_VAULT) emoji = "📁";
                holder.tvIcon.setText(emoji);
            }
        }

        if (isSelectionActive) {
            holder.checkBox.setVisibility(View.VISIBLE);
            holder.btnMore.setVisibility(View.GONE);
            holder.checkBox.setOnCheckedChangeListener(null);
            holder.checkBox.setChecked(selectedItems.contains(item));
            holder.itemView.setBackgroundColor(selectedItems.contains(item) ? 0xFF333333 : 0x00000000);

            holder.itemView.setOnClickListener(v -> {
                if (selectedItems.contains(item)) selectedItems.remove(item);
                else selectedItems.add(item);
                notifyItemChanged(position);
                if (selectionListener != null) selectionListener.onSelectionChanged(selectedItems.size());
            });
            holder.checkBox.setOnClickListener(v -> holder.itemView.performClick());
            holder.itemView.setOnLongClickListener(null);
        } else {
            holder.checkBox.setVisibility(View.GONE);
            holder.itemView.setBackgroundColor(0x00000000);

            if (mode == MODE_SHARED) {
                holder.btnMore.setVisibility(View.GONE);
            } else {
                holder.btnMore.setVisibility(View.VISIBLE);
                holder.btnMore.setOnClickListener(v -> showPopupMenu(v, item));
            }

            holder.itemView.setOnClickListener(v -> listener.onItemClick(item));

            if (!item.isFolder()) {
                holder.itemView.setOnLongClickListener(v -> {
                    selectedItems.add(item);
                    setSelectionMode(true);
                    if (selectionListener != null) selectionListener.onSelectionChanged(selectedItems.size());
                    return true;
                });
            } else {
                holder.itemView.setOnLongClickListener(null);
            }
        }

        if (!item.isFolder() && item.getPath().equals(playingSongPath)) {
            holder.tvName.setTextColor(iconColor);
            if (holder.eqAnim != null) {
                holder.eqAnim.setColor(iconColor);
                holder.eqAnim.setVisibility(View.VISIBLE);
                holder.eqAnim.setPlaying(isPlaying);
            }
        } else {
            holder.tvName.setTextColor(0xFFFFFFFF);
            if (holder.eqAnim != null) {
                holder.eqAnim.setVisibility(View.GONE);
                holder.eqAnim.setPlaying(false);
            }
        }
    }

    private byte[] getEmbeddedArt(String contentUriString) {
        try {
            android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
            mmr.setDataSource(context, android.net.Uri.parse(contentUriString));
            byte[] art = mmr.getEmbeddedPicture();
            mmr.release();
            return art;
        } catch (Exception e) {
            return null;
        }
    }

    private void showPopupMenu(View view, MusicItem item) {
        PopupMenu popup = new PopupMenu(context, view);

        if (mode == MODE_VAULT || mode == MODE_PRIVATE || mode == MODE_SEARCH || mode == MODE_PUBLIC) {
            popup.getMenu().add(context.getString(R.string.action_add_to_playlist));
        }
        if (queueEnabled && !isPublicRootFolder(item)) {
            popup.getMenu().add(context.getString(R.string.action_add_to_queue));
        }
        popup.getMenu().add(context.getString(R.string.action_share));

        if (item.isFolder()) {
            boolean isDownloaded = false;
            try {
                if (offlineDB != null) isDownloaded = offlineDB.isPlaylistDownloaded(item.getName());
            } catch (Exception e) {}

            if (isDownloaded) popup.getMenu().add(context.getString(R.string.action_delete_offline));
            else popup.getMenu().add(context.getString(R.string.action_download_offline));
        }

        if (mode == MODE_PRIVATE) {
            if (item.isFolder() && currentPath.isEmpty() && !isPublicRootFolder(item)) {
                popup.getMenu().add(context.getString(R.string.action_edit_playlist));
            }
            popup.getMenu().add(context.getString(R.string.action_delete));
        }

        popup.setOnMenuItemClickListener(menuItem -> {
            menuListener.onMenuClick(item, menuItem.getTitle().toString());
            return true;
        });
        popup.show();
    }

    @Override
    public int getItemCount() { return items.size(); }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        ImageView ivIcon;
        TextView tvIcon, tvName, tvArtist;
        ImageView btnMore;
        CheckBox checkBox;
        MiniEqView eqAnim;

        public ViewHolder(@NonNull View itemView) {
            super(itemView);
            ivIcon = itemView.findViewById(R.id.iv_icon);
            tvIcon = itemView.findViewById(R.id.tv_icon);
            tvName = itemView.findViewById(R.id.tv_name);
            tvArtist = itemView.findViewById(R.id.tv_artist);
            btnMore = itemView.findViewById(R.id.btn_more);
            checkBox = itemView.findViewById(R.id.checkbox_select);
            eqAnim = itemView.findViewById(R.id.eq_anim);
        }
    }
    private boolean isPublicRootFolder(MusicItem item) {
        return item.isFolder() && ("General".equals(item.getName())
                || "General".equals(item.getPath())
                || "Playlists Públiques".equals(item.getPath()));
    }

    public void setCoverUsername(String username) {
        this.currentUsername = username;
    }
}