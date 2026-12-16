package jadx.core.utils.android;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Android-safe replacement for desktop Res9patchStreamDecoder.
 * Desktop JADX uses javax.imageio.ImageIO and java.awt.image.BufferedImage which do not exist on Android ART
 * and otherwise throw NoClassDefFoundError inside TaskExecutor worker threads when saving .9.png resources.
 * Returning false instructs ResourcesLoader to keep the original PNG bytes cleanly without crashing.
 */
public class Res9patchStreamDecoder {

    public boolean decode(InputStream in, OutputStream out) {
        return false;
    }
}
