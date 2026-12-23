package tato

import com.sun.jna.Library as JnaLibrary
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import java.io.File

internal interface PlayerApi : JnaLibrary {
    fun mpv_create(): Pointer?
    fun mpv_initialize(handle: Pointer): Int
    fun mpv_set_option_string(handle: Pointer, name: String, value: String): Int
    fun mpv_set_property_string(handle: Pointer, name: String, value: String): Int
    fun mpv_get_property_string(handle: Pointer, name: String): Pointer?
    fun mpv_command(handle: Pointer, args: StringArray): Int
    fun mpv_free(data: Pointer)
    fun mpv_terminate_destroy(handle: Pointer)
}

class Mpv(binary: File, windowHandle: Long?) : AutoCloseable {
    private val api = Native.load(binary.absolutePath, PlayerApi::class.java,
        mapOf(JnaLibrary.OPTION_STRING_ENCODING to "UTF-8"))
    private val handle = checkNotNull(api.mpv_create()) { "无法启动 libmpv" }
    private var closed = false

    init {
        try {
            fun option(key: String, text: String) {
                check(api.mpv_set_option_string(handle, key, text) >= 0) { "播放器选项不可用 " + key }
            }
            option("config", "no")
            option("load-scripts", "no")
            option("ytdl", "no")
            option("terminal", "no")
            option("idle", "yes")
            option("keep-open", "yes")
            option("cache", "yes")
            option("cache-secs", "35")
            option("demuxer-max-bytes", "48MiB")
            option("demuxer-max-back-bytes", "8MiB")
            option("input-default-bindings", "no")
            if (windowHandle == null) {
                option("vo", "null")
                option("ao", "null")
            } else {
                option("wid", windowHandle.toString())
                option("hwdec", "auto-safe")
            }
            check(api.mpv_initialize(handle) >= 0)
        } catch (error: Throwable) {
            api.mpv_terminate_destroy(handle)
            throw error
        }
    }

    @Synchronized fun get(name: String): String? {
        if (closed) return null
        val value = api.mpv_get_property_string(handle, name) ?: return null
        return try { value.getString(0, "UTF-8") } finally { api.mpv_free(value) }
    }
    @Synchronized fun set(name: String, value: String) {
        if (!closed) api.mpv_set_property_string(handle, name, value)
    }
    @Synchronized fun command(vararg args: String) {
        if (!closed) check(api.mpv_command(handle, StringArray(args, "UTF-8")) >= 0) { "播放器请求失败" }
    }
    fun open(source: String, position: Long) {
        set("pause", "no")
        set("start", (position / 1000.0).toString())
        command("loadfile", source, "replace")
    }
    fun ms(key: String): Long = ((get(key)?.toDoubleOrNull() ?: 0.0) * 1000).toLong()
    fun toggle() = command("cycle", "pause")
    fun seek(position: Long) = command("seek", (position / 1000.0).toString(), "absolute+exact")
    override fun close() = synchronized(this) {
        if (!closed) {
            closed = true
            api.mpv_terminate_destroy(handle)
        }
    }
}
