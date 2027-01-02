import java.io.File;
import java.net.URL;
import java.nio.file.Path;
import java.util.Map;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Loader;
import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avformat.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

// The native archive, not a Maven native classifier or the toolchain PATH,
// must satisfy JavaCPP's library lookup. Mirror FfmpegNatives.register().
public final class WindowsJniSmoke {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        File dir = Path.of(args[0]).toRealPath().toFile();
        var field = Loader.class.getDeclaredField("foundLibraries");
        field.setAccessible(true);
        var found = (Map<String, URL[]>) field.get(null);
        for (File file : dir.listFiles()) {
            String name = file.getName();
            if (!name.endsWith(".dll")) continue;
            String stem = name.substring(0, name.length() - 4);
            URL[] urls = {file.toURI().toURL()};
            found.put(stem, urls);
            if (stem.matches(".+-[0-9]+")) {
                int dash = stem.lastIndexOf('-');
                found.put(stem.substring(0, dash) + "@." + stem.substring(dash + 1), urls);
            }
        }

        // Load the standalone JavaCPP runtime before any Pointer subclass.
        String runtime = Loader.load(BytePointer.class);
        if (runtime == null || !Path.of(runtime).toRealPath().equals(dir.toPath().resolve("jnijavacpp.dll"))) {
            throw new AssertionError("Unexpected JavaCPP runtime: " + runtime);
        }
        // Exercise Pointer JNI against that explicitly loaded runtime.
        try (var pointer = new BytePointer(1)) {
            pointer.put(0, (byte) 42);
            if (pointer.get(0) != 42) throw new AssertionError("BytePointer round trip failed");
        }
        for (String module : new String[] {"avutil", "swresample", "swscale", "avcodec", "avformat", "avfilter", "avdevice"}) {
            Class<?> binding = Class.forName("org.bytedeco.ffmpeg.global." + module);
            String library = Loader.load(binding);
            if (library == null || !Path.of(library).toRealPath().equals(dir.toPath().resolve("jni" + module + ".dll"))) {
                throw new AssertionError("Unexpected library for " + module + ": " + library);
            }
        }
        if ((avcodec_version() >>> 16) != 62 || (avformat_version() >>> 16) != 62 || (avutil_version() >>> 16) != 60) {
            throw new AssertionError("Unexpected FFmpeg ABI");
        }
        if (!"https".equals(avio_find_protocol_name("https://example.com"))) {
            throw new AssertionError("Missing https/TLS protocol in avformat");
        }
        var decoder = avcodec_find_decoder(AV_CODEC_ID_H264);
        if (decoder == null || decoder.isNull()) throw new AssertionError("Missing H.264 decoder");
        var context = avcodec_alloc_context3(decoder);
        if (context == null || context.isNull()) throw new AssertionError("Could not allocate decoder context");
        try {
            int result = avcodec_open2(context, decoder, (org.bytedeco.ffmpeg.avutil.AVDictionary) null);
            if (result < 0) throw new AssertionError("Could not open H.264 decoder: " + result);
        } finally {
            avcodec_free_context(context);
        }
        System.out.println("JavaCPP loaded all seven FFmpeg JNI DLLs and opened the H.264 decoder (" + Loader.getPlatform() + ")");
    }
}
