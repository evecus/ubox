package com.whl.quickjs.wrapper

import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue

/**
 * https://youtu.be/7_caITSjk1k
 * 借助 PhantomReference + ReferenceQueue 在 GC 后释放 native 指针.
 */
internal abstract class NativeCleaner<T> {

    private val phantomReferences = HashSet<NativeReference<T>>()
    private val referenceQueue = ReferenceQueue<T>()

    /** Returns the size of not removed objects. */
    fun size(): Int {
        return phantomReferences.size
    }

    /**
     * Registers the object and the native pointer to this cleaner.
     *
     * @param referent the object
     * @param pointer  the native pointer
     */
    fun register(referent: T, pointer: Long) {
        phantomReferences.add(NativeReference(referent, pointer, referenceQueue))
    }

    /**
     * Releases the native resources associated with the native pointer.
     * It's called in [clean] on objects recycled by GC,
     * or in [forceClean] on all objects.
     * It's only called once on each object.
     *
     * @param pointer the native pointer
     */
    abstract fun onRemove(pointer: Long)

    /** Calls [onRemove] on objects recycled by GC. */
    @Suppress("UNCHECKED_CAST")
    fun clean() {
        while (true) {
            val ref = referenceQueue.poll() as NativeReference<T>? ?: break
            if (phantomReferences.contains(ref)) {
                onRemove(ref.pointer)
                phantomReferences.remove(ref)
            }
        }
    }

    /** Calls [onRemove] on all objects. */
    fun forceClean() {
        for (ref in phantomReferences) {
            onRemove(ref.pointer)
        }
        phantomReferences.clear()
    }

    private class NativeReference<T>(
        referent: T,
        val pointer: Long,
        q: ReferenceQueue<in T>,
    ) : PhantomReference<T>(referent, q)
}
