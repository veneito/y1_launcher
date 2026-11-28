package com.themoon.y1.adapters;

import com.themoon.y1.StoragePaths;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.themoon.y1.MainActivity;
import com.themoon.y1.R;
import com.themoon.y1.ThemeManager;
import com.themoon.y1.models.SongItem;

import java.io.File;
import java.util.List;

public class CategoryListAdapter extends BaseAdapter {
    private List<String> items;
    private String type;

    // 🚀 스크롤 할 때 버벅거리지 않도록 이미지를 기억해두는 '메모리 캐시 금고'입니다!
    private static LruCache<String, Drawable> coverCache;

    private static class AlbumViewHolder {
        LinearLayout rowView;
        ImageView ivCover;
        TextView tvTitle;
        TextView tvArtist;

        AlbumViewHolder(LinearLayout rowView, ImageView ivCover, TextView tvTitle, TextView tvArtist) {
            this.rowView = rowView;
            this.ivCover = ivCover;
            this.tvTitle = tvTitle;
            this.tvArtist = tvArtist;
        }
    }

    public CategoryListAdapter(List<String> items, String type) {
        this.items = items;
        this.type = type;

        if (coverCache == null) {
            coverCache = new LruCache<>(50); // 최대 50개의 앨범 아트를 메모리에 안전하게 기억
        }
    }

    private static final java.util.concurrent.ExecutorService COVER_LOADER = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static Drawable defaultCoverDrawable;
    private static java.util.HashMap<String, String> albumArtistMap;
    private static int albumArtistMapSize = -1;

    private static String albumArtist(String album) {
        if (albumArtistMap == null || albumArtistMapSize != MainActivity.customLibrary.size()) {
            java.util.HashMap<String, String> m = new java.util.HashMap<>();
            for (SongItem song : MainActivity.customLibrary) {
                if (song.album != null && song.artist != null && !song.artist.isEmpty() && !m.containsKey(song.album)) {
                    m.put(song.album, song.artist);
                }
            }
            albumArtistMap = m;
            albumArtistMapSize = MainActivity.customLibrary.size();
        }
        String a = albumArtistMap.get(album);
        return a != null ? a : "Unknown Artist";
    }

    // Fork: "3 albums" under each artist
    private static java.util.HashMap<String, java.util.HashSet<String>> artistAlbums;
    private static int artistAlbumsSize = -1;
    private static String artistAlbumCount(String artist) { // built once per library, not per row (keeps scrolling smooth)
        if (artistAlbums == null || artistAlbumsSize != MainActivity.customLibrary.size()) {
            java.util.HashMap<String, java.util.HashSet<String>> m = new java.util.HashMap<>();
            for (SongItem song : MainActivity.customLibrary) {
                if (song.album == null) continue;
                for (String ar : MainActivity.splitArtists(song.artist)) {
                    java.util.HashSet<String> s = m.get(ar);
                    if (s == null) m.put(ar, s = new java.util.HashSet<>());
                    s.add(song.album);
                }
            }
            artistAlbums = m;
            artistAlbumsSize = MainActivity.customLibrary.size();
        }
        java.util.HashSet<String> s = artistAlbums.get(artist);
        int n = s == null ? 0 : s.size();
        return n + (n == 1 ? " album" : " albums");
    }

    private static Drawable defaultCover(float d) {
        if (defaultCoverDrawable == null) {
            int size = (int) (60 * d);
            Bitmap b = BitmapFactory.decodeResource(MainActivity.instance.getResources(), R.drawable.default_album);
            defaultCoverDrawable = new BitmapDrawable(MainActivity.instance.getResources(), Bitmap.createScaledBitmap(b, size, size, true));
            defaultCoverDrawable.setBounds(0, 0, size, size);
        }
        return defaultCoverDrawable;
    }

    // Fork: small album cover as a view's background (song rows in playlists); cached, loaded on COVER_LOADER
    public static void loadCoverInto(final View target, final String album, final float d) {
        target.setTag(album);
        if (coverCache == null) coverCache = new LruCache<>(50);
        Drawable hit = coverCache.get(album);
        if (hit != null) { target.setBackground(hit.getConstantState().newDrawable()); return; }
        target.setBackground(defaultCover(d).getConstantState().newDrawable());
        COVER_LOADER.execute(new Runnable() {
            @Override
            public void run() {
                final Drawable cover = buildCover(album, d);
                if (cover == null) return;
                target.post(new Runnable() {
                    @Override
                    public void run() {
                        coverCache.put(album, cover);
                        if (album.equals(target.getTag())) target.setBackground(cover.getConstantState().newDrawable());
                    }
                });
            }
        });
    }

    // Runs on COVER_LOADER: finds the album's art (saved path, manual cover, embedded tag) and scales it.
    public static Drawable buildCover(String name, float d) { // fork: also used by the album page header
        return buildCover(name, d, false);
    }

    // Fork: byArtist = first cover found among the artist's songs (artists list, artist page header)
    public static Drawable buildCover(String name, float d, boolean byArtist) {
        Drawable leftDrawable = null;
        try {
                String artPath = "";
                byte[] embeddedPic = null;

                for (SongItem song : MainActivity.customLibrary) {
                    if (byArtist ? MainActivity.hasArtist(song.artist, name) : (song.album != null && song.album.equals(name))) {
                        String trackPath = song.file.getAbsolutePath();

                        if (MainActivity.instance.prefs != null) {
                            String savedPath = MainActivity.instance.prefs.getString("album_art_" + trackPath, "");
                            if (!savedPath.isEmpty() && new File(savedPath).exists()) {
                                artPath = savedPath;
                                break;
                            }
                        }

                        String safeFileName = song.file.getName().replace(".mp3", "").replace(".flac", "").replace(".wav", "").replace(".m4a", "").replace(".aac", "").replace(".ogg", "");
                        File manualCoverFile = new File(StoragePaths.getCoversDir(), safeFileName + ".jpg");
                        if (manualCoverFile.exists()) {
                            artPath = manualCoverFile.getAbsolutePath();
                            break;
                        }

                        if (embeddedPic == null) {
                            if (trackPath.toLowerCase().endsWith(".opus")) {
                                try {
                                    Object[] opusTags = com.themoon.y1.managers.AudioPlayerManager.getInstance().extractOpusMetadata(new File(trackPath));
                                    if (opusTags != null && opusTags.length > 5 && opusTags[5] != null) {
                                        embeddedPic = (byte[]) opusTags[5];
                                    }
                                } catch (Exception e) {}
                            } else if (trackPath.toLowerCase().endsWith(".flac")) {
                                try {
                                    Object[] flacTags = com.themoon.y1.managers.AudioPlayerManager.getInstance().extractFlacMetadata(new File(trackPath));
                                    if (flacTags != null && flacTags.length > 5 && flacTags[5] != null) {
                                        embeddedPic = (byte[]) flacTags[5];
                                    }
                                } catch (Exception e) {}
                            } else {
                                android.media.MediaMetadataRetriever mmr = null;
                                java.io.FileInputStream fis = null;
                                try {
                                    mmr = new android.media.MediaMetadataRetriever();
                                    fis = new java.io.FileInputStream(trackPath);
                                    mmr.setDataSource(fis.getFD());
                                    byte[] pic = mmr.getEmbeddedPicture();
                                    if (pic != null && pic.length > 0) {
                                        embeddedPic = pic;
                                    }
                                } catch (Exception e) {
                                } finally {
                                    try { if (fis != null) fis.close(); } catch (Exception e) {}
                                    try { if (mmr != null) mmr.release(); } catch (Exception e) {}
                                }
                            }
                        }
                    }
                }

                int size = (int) (60 * d); // 🚀 60dp 썸네일 크기
                Bitmap bmp = null;

                if (!artPath.isEmpty()) {
                    try {
                        BitmapFactory.Options opts = new BitmapFactory.Options();
                        opts.inSampleSize = 2;
                        bmp = BitmapFactory.decodeFile(artPath, opts);
                    } catch (Throwable e) {}
                } else if (embeddedPic != null) {
                    try {
                        BitmapFactory.Options opts = new BitmapFactory.Options();
                        opts.inSampleSize = 2;
                        bmp = BitmapFactory.decodeByteArray(embeddedPic, 0, embeddedPic.length, opts);
                    } catch (Throwable e) {}
                }

                if (bmp == null) {
                    bmp = BitmapFactory.decodeResource(MainActivity.instance.getResources(), R.drawable.default_album);
                }

                if (bmp != null) {
                    Bitmap scaled = Bitmap.createScaledBitmap(bmp, size, size, true);
                    if (byArtist) { // round once here: a clipped view per row would redraw in software on every scroll frame
                        Bitmap round = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                        android.graphics.Canvas c = new android.graphics.Canvas(round);
                        android.graphics.Paint pt = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                        pt.setShader(new android.graphics.BitmapShader(scaled, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP));
                        c.drawCircle(size / 2f, size / 2f, size / 2f, pt);
                        scaled = round;
                    }
                    leftDrawable = new BitmapDrawable(MainActivity.instance.getResources(), scaled);
                    leftDrawable.setBounds(0, 0, size, size);
                }
        } catch (Throwable t) {
            return null;
        }
        return leftDrawable;
    }

    private boolean isArtistType() { // fork: artists get a round cover and an album count
        return type != null && (type.equals("ARTIST") || type.equals("YEAR_ARTIST") || type.equals("GENRE_ARTIST"));
    }

    private boolean isAlbumType() {
        return type != null && (isArtistType() || type.equals("ALBUM") || type.equals("ARTIST_ALBUM") || 
               type.equals("YEAR_ARTIST_ALBUM") || type.equals("GENRE_ARTIST_ALBUM"));
    }

    @Override
    public int getViewTypeCount() {
        return 2;
    }

    @Override
    public int getItemViewType(int position) {
        return isAlbumType() ? 0 : 1;
    }

    @Override
    public int getCount() { return items.size(); }

    @Override
    public Object getItem(int position) { return items.get(position); }

    @Override
    public long getItemId(int position) { return position; }

    @Override
    public View getView(final int position, View convertView, ViewGroup parent) {
        final String name = items.get(position);
        float d = MainActivity.instance.getResources().getDisplayMetrics().density;

        if (isAlbumType()) {
            final AlbumViewHolder holder;
            final LinearLayout rowView;

            if (convertView == null) {
                rowView = new LinearLayout(MainActivity.instance);
                rowView.setOrientation(LinearLayout.HORIZONTAL);
                rowView.setGravity(Gravity.CENTER_VERTICAL);
                rowView.setFocusable(true);
                rowView.setClickable(true);
                rowView.setSoundEffectsEnabled(false);
                rowView.setBackground(MainActivity.instance.createButtonBackground(ThemeManager.getListButtonNormalBg()));
                rowView.setPadding((int)(8 * d), (int)(6 * d), (int)(8 * d), (int)(6 * d));

                AbsListView.LayoutParams rowLp = new AbsListView.LayoutParams(
                        AbsListView.LayoutParams.MATCH_PARENT, AbsListView.LayoutParams.WRAP_CONTENT);
                rowView.setLayoutParams(rowLp);

                ImageView ivCover = new ImageView(MainActivity.instance);
                int thumbSize = (int)((isArtistType() ? 44 : 60) * d); // 🚀 60dp로 썸네일 대폭 확대!
                LinearLayout.LayoutParams imgLp = new LinearLayout.LayoutParams(thumbSize, thumbSize);
                imgLp.rightMargin = (int)(12 * d);
                ivCover.setLayoutParams(imgLp);
                ivCover.setScaleType(ImageView.ScaleType.FIT_CENTER);

                LinearLayout textContainer = new LinearLayout(MainActivity.instance);
                textContainer.setOrientation(LinearLayout.VERTICAL);
                textContainer.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
                textContainer.setLayoutParams(tcLp);

                TextView tvTitle = new TextView(MainActivity.instance);
                tvTitle.setTextSize(18f); // 🚀 기존 리스트 폰트 크기(18sp) 유지!
                tvTitle.setTextColor(ThemeManager.getTextColorPrimary());
                tvTitle.setTypeface(ThemeManager.getCustomFont(), Typeface.BOLD);
                tvTitle.setSingleLine(true);
                tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.MARQUEE);
                tvTitle.setMarqueeRepeatLimit(-1);

                TextView tvArtist = new TextView(MainActivity.instance);
                tvArtist.setTextSize(14f); // 🚀 아티스트 이름도 시원하게 키움(14sp)!
                tvArtist.setTextColor(ThemeManager.getTextColorPrimary() & 0xAAFFFFFF);
                tvArtist.setTypeface(ThemeManager.getCustomFont(), Typeface.NORMAL);
                tvArtist.setSingleLine(true);
                tvArtist.setEllipsize(android.text.TextUtils.TruncateAt.MARQUEE);
                tvArtist.setMarqueeRepeatLimit(-1);

                textContainer.addView(tvTitle);
                textContainer.addView(tvArtist);

                rowView.addView(ivCover);
                rowView.addView(textContainer);

                holder = new AlbumViewHolder(rowView, ivCover, tvTitle, tvArtist);
                rowView.setTag(holder);
            } else {
                rowView = (LinearLayout) convertView;
                holder = (AlbumViewHolder) rowView.getTag();
            }

            holder.tvTitle.setText(name);

            // 🚀 [추가] 앨범 아티스트 이름 조회 및 하단 표시!
            String artistName = isArtistType() ? artistAlbumCount(name) : albumArtist(name);
            holder.tvArtist.setText(artistName);

            // 1. 메모리 금고에 이미 불러온 그림이 있는지 확인!
            final String cacheKey = (isArtistType() ? "artist:" : "") + name;
            final boolean byArtist = isArtistType();
            Drawable leftDrawable = coverCache.get(cacheKey);

            // Fork: a cache miss shows the default art now and loads the real cover in the background
            // (it opens the song file and decodes the picture, which stalled scrolling on the UI thread)
            holder.ivCover.setTag(name);
            if (leftDrawable == null) {
                leftDrawable = defaultCover(d);
                final ImageView target = holder.ivCover;
                final float density = d;
                COVER_LOADER.execute(new Runnable() {
                    @Override
                    public void run() {
                        final Drawable cover = buildCover(name, density, byArtist);
                        if (cover == null) return;
                        target.post(new Runnable() {
                            @Override
                            public void run() {
                                coverCache.put(cacheKey, cover);
                                if (name.equals(target.getTag())) target.setImageDrawable(cover);
                            }
                        });
                    }
                });
            }

            holder.ivCover.setImageDrawable(leftDrawable);

            rowView.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View v, boolean hasFocus) {
                    if (hasFocus) {
                        rowView.setBackground(MainActivity.instance.createButtonBackground(ThemeManager.getListButtonFocusedBg()));
                        int focusedColor = ThemeManager.getListButtonFocusedTextColor();
                        if (focusedColor == 0) focusedColor = 0xFF000000;
                        holder.tvTitle.setTextColor(focusedColor);
                        holder.tvArtist.setTextColor(focusedColor & 0xCCFFFFFF);
                        holder.tvTitle.setSelected(true);
                        holder.tvArtist.setSelected(true);
                        MainActivity.instance.showFastScrollLetter(name);
                    } else {
                        rowView.setBackground(MainActivity.instance.createButtonBackground(ThemeManager.getListButtonNormalBg()));
                        int normalColor = ThemeManager.getTextColorPrimary();
                        holder.tvTitle.setTextColor(normalColor);
                        holder.tvArtist.setTextColor(normalColor & 0xAAFFFFFF);
                        holder.tvTitle.setSelected(false);
                        holder.tvArtist.setSelected(false);
                    }
                }
            });

            rowView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    MainActivity.instance.clickFeedback();
                    MainActivity.instance.virtualQueryType = type;
                    MainActivity.instance.virtualQueryValue = name;
                    MainActivity.instance.currentBrowserMode = MainActivity.BROWSER_VIRTUAL_SONGS;
                    MainActivity.instance.buildVirtualSongs();
                }
            });

            return rowView;
        } else {
            final Button btn;
            if (convertView == null) {
                btn = MainActivity.instance.createListButton("");
                btn.setLayoutParams(new AbsListView.LayoutParams(
                        AbsListView.LayoutParams.MATCH_PARENT,
                        AbsListView.LayoutParams.WRAP_CONTENT));
            } else {
                btn = (Button) convertView;
            }

            btn.setText("👤 " + name);
            btn.setCompoundDrawables(null, null, null, null);

            btn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View v, boolean hasFocus) {
                    if (hasFocus) {
                        btn.setBackground(MainActivity.instance.createButtonBackground(ThemeManager.getListButtonFocusedBg()));
                        btn.setTextColor(ThemeManager.getListButtonFocusedTextColor());
                        MainActivity.instance.showFastScrollLetter(name);
                        btn.setSelected(true);
                    } else {
                        btn.setBackground(MainActivity.instance.createButtonBackground(ThemeManager.getListButtonNormalBg()));
                        btn.setTextColor(ThemeManager.getTextColorPrimary());
                        btn.setSelected(false);
                    }
                }
            });

            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    MainActivity.instance.clickFeedback();
                    MainActivity.instance.virtualQueryType = type;
                    MainActivity.instance.virtualQueryValue = name;
                    MainActivity.instance.currentBrowserMode = MainActivity.BROWSER_VIRTUAL_SONGS;
                    MainActivity.instance.buildVirtualSongs();
                }
            });

            return btn;
        }
    }
}