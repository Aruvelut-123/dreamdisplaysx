package com.dreamdisplaysx.platform.client.render

//? if >=1.21.11 {
import com.mojang.blaze3d.systems.RenderSystem
//? if <26.3 {
import com.mojang.blaze3d.opengl.GlTexture
import com.mojang.blaze3d.textures.GpuTexture
//?}
//?}
import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.renderer.texture.DynamicTexture
import org.lwjgl.opengl.GL11
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Uploads raw video frames to Minecraft textures on `OpenGL` and backend-neutral renderers. */
object TextureUploadUtil {
    /** Enables bilinear filtering on a texture (default is nearest-neighbor). */
    fun applyBilinearFilter(tex: DynamicTexture) {
        if (!RenderBackendCompat.canUseDirectOpenGl()) return
        //? if >=1.21.11 {
        val glId = (tex.getTexture() as? GlTexture)?.glId() ?: return
        //?} else
        /*val glId = tex.getId()*/
        // Bind through the state cache
        bindTexture2D(stateCache = true, id = glId)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
        bindTexture2D(stateCache = true, id = 0)
    }

    /** Uploads raw pixels into a [DynamicTexture] across both legacy GL-id and new GpuTexture APIs. */
    fun uploadDynamicTexture(
        texture: DynamicTexture,
        src: ByteBuffer,
        w: Int,
        h: Int,
        format: UploadPixelFormat,
        glUploader: () -> AsyncTextureUploader,
        rgbaScratch: ByteBuffer?,
        setRgbaScratch: (ByteBuffer) -> Unit,
    ) {
        //? if >=1.21.11 {
        upload(
            texture = texture.getTexture(),
            src = src,
            w = w,
            h = h,
            format = format,
            glUploader = glUploader,
            rgbaScratch = rgbaScratch,
            setRgbaScratch = setRgbaScratch,
        )
        //?} else
        /*glUploader().upload(texture.getId(), src, w, h, format)*/
    }

    //? if >=1.21.11 {
    /** Uploads a raw RGB24 video frame to a Minecraft texture. */
    fun uploadRgb(
        texture: GpuTexture,
        src: ByteBuffer,
        w: Int,
        h: Int,
        glUploader: () -> AsyncTextureUploader,
        rgbaScratch: ByteBuffer?,
        setRgbaScratch: (ByteBuffer) -> Unit,
    ) = upload(
        texture = texture,
        src = src,
        w = w,
        h = h,
        format = UploadPixelFormat.RGB24,
        glUploader = glUploader,
        rgbaScratch = rgbaScratch,
        setRgbaScratch = setRgbaScratch,
    )

    /** Uploads texture data to a Minecraft texture. */
    fun upload(
        texture: GpuTexture,
        src: ByteBuffer,
        w: Int,
        h: Int,
        format: UploadPixelFormat,
        glUploader: () -> AsyncTextureUploader,
        rgbaScratch: ByteBuffer?,
        setRgbaScratch: (ByteBuffer) -> Unit,
    ) {
        if (texture.isClosed) return
        if (texture is GlTexture && RenderBackendCompat.canUseDirectOpenGl()) {
            glUploader().upload(texture.glId(), src, texture.getWidth(0), texture.getHeight(0), format)
            return
        }

        // R8 and true RGBA32 are uploaded as-is; BGRA32 must be reordered to RGBA for the
        // command-encoder path (which only knows NativeImage formats); RGB24 gets expanded.
        if (format == UploadPixelFormat.BGRA32) {
            val rgbaSize = w * h * 4
            val rgba = rgbaScratch?.takeIf { it.capacity() >= rgbaSize }
                ?: ByteBuffer.allocateDirect(rgbaSize).order(ByteOrder.nativeOrder()).also(setRgbaScratch)
            bgraToRgba(src, rgba, w, h)
            writeToTexture(texture, rgba, w, h, NativeImage.Format.RGBA)
            return
        }

        // RGBA32 and R8 are uploaded as-is; only RGB24 needs the expansion pass below
        if (format != UploadPixelFormat.RGB24) {
            writeToTexture(texture, src, w, h, format.nativeImageFormat)
            return
        }

        val rgbaSize = w * h * 4
        val rgba = rgbaScratch?.takeIf { it.capacity() >= rgbaSize }
            ?: ByteBuffer.allocateDirect(rgbaSize).order(ByteOrder.nativeOrder()).also(setRgbaScratch)
        rgbToRgba(src, rgba, w, h)
        writeToTexture(texture, rgba, w, h, NativeImage.Format.RGBA)
    }

    /**
     * Uploads one packed I420 frame from [src] into the three plane textures. On the direct-GL
     * backend all three planes go through a single PBO pass ([AsyncTextureUploader.uploadPlanar]);
     * otherwise each plane falls back to the command-encoder write.
     */
    fun uploadPlanar(
        y: GpuTexture, u: GpuTexture, v: GpuTexture,
        src: ByteBuffer,
        glUploader: () -> AsyncTextureUploader,
    ) {
        if (y.isClosed || u.isClosed || v.isClosed) return
        if (y is GlTexture && u is GlTexture && v is GlTexture && RenderBackendCompat.canUseDirectOpenGl()) {
            glUploader().uploadPlanar(
                y.glId(), y.getWidth(0), y.getHeight(0),
                u.glId(), u.getWidth(0), u.getHeight(0),
                v.glId(), v.getWidth(0), v.getHeight(0),
                src,
            )
            return
        }

        var offset = 0
        for (texture in arrayOf(y, u, v)) {
            val planeBytes = texture.getWidth(0) * texture.getHeight(0)
            val view = src.duplicate()
            view.position(src.position() + offset).limit(src.position() + offset + planeBytes)
            writeToTexture(
                texture,
                view,
                texture.getWidth(0),
                texture.getHeight(0),
                UploadPixelFormat.R8.nativeImageFormat
            )
            offset += planeBytes
        }
    }

    /** Cached `writeToTexture` overload for one command-encoder class. */
    private class WriteMethod(val method: Method, val takesFormat: Boolean)

    /** Upstream 1d9120aa: resolves each encoder class' overload once instead of per uploaded frame. */
    private val writeMethods = java.util.concurrent.ConcurrentHashMap<Class<*>, WriteMethod>()

    private fun resolveWriteMethod(encoderClass: Class<*>): WriteMethod {
        val int = Int::class.javaPrimitiveType
        return try {
            WriteMethod(
                encoderClass.getMethod(
                    "writeToTexture",
                    GpuTexture::class.java,
                    ByteBuffer::class.java,
                    NativeImage.Format::class.java,
                    int, int, int, int, int, int,
                ),
                takesFormat = true,
            )
        } catch (_: NoSuchMethodException) {
            WriteMethod(
                encoderClass.getMethod(
                    "writeToTexture",
                    GpuTexture::class.java,
                    ByteBuffer::class.java,
                    int, int, int, int, int, int,
                ),
                takesFormat = false,
            )
        }
    }

    /** Write to a Minecraft texture using the `writeToTexture` method. */
    private fun writeToTexture(texture: GpuTexture, pixels: ByteBuffer, w: Int, h: Int, format: NativeImage.Format) {
        val encoder = RenderSystem.getDevice().createCommandEncoder()
        val write = writeMethods.getOrPut(encoder.javaClass) { resolveWriteMethod(encoder.javaClass) }
        if (write.takesFormat) {
            write.method.invokeOrThrowTarget(encoder, texture, pixels, format, 0, 0, 0, 0, w, h)
        } else {
            write.method.invokeOrThrowTarget(encoder, texture, pixels, 0, 0, 0, 0, w, h)
        }
    }

    /** Invokes the given method on the given target. Throws the target exception if any. */
    private fun Method.invokeOrThrowTarget(target: Any, vararg args: Any?) {
        try {
            invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
    //?}

    private const val CONVERT_CHUNK_PIXELS = 4096
    private val rgbConvertBuf = ThreadLocal.withInitial { ByteArray(CONVERT_CHUNK_PIXELS * 3) }
    private val rgbaConvertBuf = ThreadLocal.withInitial { ByteArray(CONVERT_CHUNK_PIXELS * 4) }

    /** RGB24 -> RGBA32 conversion. */
    private fun rgbToRgba(src: ByteBuffer, dst: ByteBuffer, w: Int, h: Int) {
        val pixels = w * h
        val size = pixels * 3
        if (size <= 0 || src.remaining() < size) return

        val savedLimit = src.limit()
        val savedPos = src.position()
        src.limit(savedPos + size)
        dst.clear()

        val inBuf = rgbConvertBuf.get()
        val outBuf = rgbaConvertBuf.get()
        var remaining = pixels
        while (remaining > 0) {
            val count = minOf(remaining, CONVERT_CHUNK_PIXELS)
            val inBytes = count * 3
            val outBytes = count * 4
            src.get(inBuf, 0, inBytes)
            var si = 0
            var di = 0
            while (si < inBytes) {
                outBuf[di] = inBuf[si]
                outBuf[di + 1] = inBuf[si + 1]
                outBuf[di + 2] = inBuf[si + 2]
                outBuf[di + 3] = 0xFF.toByte()
                si += 3
                di += 4
            }
            dst.put(outBuf, 0, outBytes)
            remaining -= count
        }

        dst.flip()
        src.limit(savedLimit)
        src.position(savedPos)
    }

    /** BGRA32 -> RGBA32 conversion (libvlc RV32 data is BGRA; used on the non-direct-GL upload path). */
    private fun bgraToRgba(src: ByteBuffer, dst: ByteBuffer, w: Int, h: Int) {
        val pixels = w * h
        val size = pixels * 4
        if (size <= 0 || src.remaining() < size) return

        val savedLimit = src.limit()
        val savedPos = src.position()
        src.limit(savedPos + size)
        dst.clear()

        val buf = rgbaConvertBuf.get()
        var remaining = pixels
        while (remaining > 0) {
            val count = minOf(remaining, CONVERT_CHUNK_PIXELS)
            val bytes = count * 4
            src.get(buf, 0, bytes)
            var i = 0
            while (i < bytes) {
                val b = buf[i]
                buf[i] = buf[i + 2]
                buf[i + 2] = b
                i += 4
            }
            dst.put(buf, 0, bytes)
            remaining -= count
        }

        dst.flip()
        src.limit(savedLimit)
        src.position(savedPos)
    }
}
