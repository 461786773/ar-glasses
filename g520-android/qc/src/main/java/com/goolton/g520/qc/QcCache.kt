package com.goolton.g520.qc

/**
 * 质检结果的内存缓存。
 *
 * 键包含 `(fileName, sizeBytes, takenAtMs, paramsHash)`：
 * - 文件名可能在不同目录重复，必须靠 size/takenAt 区分；
 * - `paramsHash` 覆盖模型版本 + 全部阈值，换模型或改阈值后旧结果自动失效。
 *
 * 生产实现应换成 Room / DataStore；本类用于验证流程与单测。
 */
class QcCache {

    data class Key(
        val fileName: String,
        val sizeBytes: Long,
        val takenAtMs: Long,
        val paramsHash: String,
    )

    data class Entry(
        val qc: PhotoQc,
        /** 事件嵌入；为 null 时下次仍需重新编码。 */
        val vector: FloatArray?,
    )

    private val map = LinkedHashMap<Key, Entry>()

    @Synchronized
    fun get(key: Key): Entry? = map[key]

    @Synchronized
    fun put(key: Key, entry: Entry) {
        map[key] = entry
    }

    @Synchronized
    fun remove(key: Key) {
        map.remove(key)
    }

    @Synchronized
    fun clear() = map.clear()

    @Synchronized
    fun size(): Int = map.size

    fun keyOf(input: QcInput, paramsHash: String): Key =
        Key(input.fileName, input.sizeBytes, input.takenAtMs, paramsHash)
}
