package com.dreamdisplaysx.api.render.texture.model

import com.dreamdisplaysx.api.DreamDisplaysXUnstableApi
import com.dreamdisplaysx.api.util.WireEnum
import com.dreamdisplaysx.api.util.wireEnumValueOf

/**
 * Texture-upload path selected for the active render backend.
 *
 * @since 1.8.x
 */
@DreamDisplaysXUnstableApi
enum class TextureUploadPath(override val wire: String) : WireEnum {
    /** Direct OpenGL PBO upload path. */
    DIRECT_OPENGL_PBO("direct_opengl_pbo"),

    /** Command encoder upload path. */
    COMMAND_ENCODER("command_encoder"),

    /** No upload path available. */
    UNKNOWN("unknown");

    companion object {
        /** Returns the enum value corresponding to the given wire value, or [UNKNOWN] if not found. */
        fun fromWire(raw: String?): TextureUploadPath = wireEnumValueOf(raw, UNKNOWN, entries)
    }
}
