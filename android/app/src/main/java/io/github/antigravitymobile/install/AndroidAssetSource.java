package io.github.antigravitymobile.install;

import android.content.res.AssetManager;

import java.io.IOException;
import java.io.InputStream;

/**
 * Thin adapter from Android APK assets to the platform-independent extractor.
 */
public final class AndroidAssetSource implements RuntimeAssetExtractor.AssetSource {
    private final AssetManager assets;

    public AndroidAssetSource(AssetManager assets) {
        if (assets == null) {
            throw new IllegalArgumentException("Android 资源管理器不能为空");
        }
        this.assets = assets;
    }

    @Override
    public InputStream open(String path) throws IOException {
        return assets.open(path, AssetManager.ACCESS_STREAMING);
    }
}
