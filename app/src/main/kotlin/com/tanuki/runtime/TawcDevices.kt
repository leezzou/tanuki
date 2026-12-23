package com.tanuki.runtime

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Android 的 /dev 通常无法列举。只为客体提供终端、标准流和常用字符设备入口。 */
internal object TawcDevices {
    fun directory(base: File) = File(base, "tawc-dev")

    private val links = buildMap {
        for (name in listOf("null", "zero", "full", "tty", "urandom", "ptmx", "pts")) put(name, "/dev/$name")
        put("random", "/dev/urandom")
        put("fd", "/proc/self/fd")
        for ((fd, name) in listOf("stdin", "stdout", "stderr").withIndex()) put(name, "/proc/self/fd/$fd")
    }

    private fun ensureDirectory(path: Path) {
        try {
            Files.createDirectory(path)
        } catch (_: FileAlreadyExistsException) {
            check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "tawcroot 设备目录被重定向" }
        }
    }

    fun prepare(base: File) {
        val dev = directory(base).toPath()
        ensureDirectory(dev)
        // 保证 readdir 可见；实际内容由更具体的 /dev/shm 私有目录绑定提供。
        ensureDirectory(dev.resolve("shm"))
        for ((name, link) in links) {
            val entry = dev.resolve(name)
            val target = File(link).toPath()
            try {
                Files.createSymbolicLink(entry, target)
            } catch (_: FileAlreadyExistsException) {
                check(Files.isSymbolicLink(entry) && Files.readSymbolicLink(entry) == target) {
                    "tawcroot 设备入口冲突：$name"
                }
            }
        }
    }
}
