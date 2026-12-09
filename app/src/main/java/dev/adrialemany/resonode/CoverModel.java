package dev.adrialemany.resonode;

import android.net.Uri;

import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.Headers;
import com.bumptech.glide.load.model.LazyHeaders;


public class CoverModel extends GlideUrl {

    private static final long REFRESH_MS = 7L * 24 * 60 * 60 * 1000;

    private final String cacheKey;

    private CoverModel(String url, Headers headers, String cacheKey) {
        super(url, headers);
        this.cacheKey = cacheKey;
    }

    @Override
    public String getCacheKey() {
        return cacheKey;
    }

    public static CoverModel of(String username, String path) {
        if (path == null || path.isEmpty() || Config.SERVER_URL == null || Config.SERVER_URL.isEmpty()) return null;
        String user = username == null ? "" : username;
        String url = Uri.parse(Config.SERVER_URL + "/cover").buildUpon()
                .appendQueryParameter("username", user)
                .appendQueryParameter("path", path)
                .build().toString();
        long offset = (path.hashCode() & 0x7fffffffL) % REFRESH_MS;
        long week = (System.currentTimeMillis() + offset) / REFRESH_MS;
        return new CoverModel(url, Headers.DEFAULT, "cover|" + user + "|" + path + "|" + week);
    }

    public static CoverModel avatar(String owner, String viewer, long version) {
        if (Config.SERVER_URL == null || Config.SERVER_URL.isEmpty()) return null;
        String url = Uri.parse(Config.SERVER_URL + "/user/avatar").buildUpon()
                .appendQueryParameter("username", owner)
                .appendQueryParameter("viewer", viewer)
                .appendQueryParameter("v", String.valueOf(version))
                .build().toString();
        Headers headers = new LazyHeaders.Builder().addHeader("x-secret-key", Config.API_SECRET_KEY).build();
        return new CoverModel(url, headers, "avatar|" + owner + "|" + version);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof CoverModel)) return false;
        CoverModel other = (CoverModel) o;
        return cacheKey.equals(other.cacheKey) && toStringUrl().equals(other.toStringUrl());
    }

    @Override
    public int hashCode() {
        return 31 * cacheKey.hashCode() + toStringUrl().hashCode();
    }
}