package io.github.kotoriinsky.tsuzuri.core

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 跨进程应答的收件箱：一边是 Binder 线程放应答，一边是等待线程取。
 *
 * 应答可能带着文件描述符，必须恰好有一方负责关：取走的归等待方，[close] 时没取走的、
 * 以及之后才到的都交给 [discard]。放入与关闭互斥，否则刚被取走的应答会被另一边当成迟到的关掉。
 */
class ReplyBox<T : Any>(private val discard: (T) -> Unit) : AutoCloseable {
    private val queue = LinkedBlockingQueue<T>()
    private var closed = false

    @Synchronized fun put(reply: T) {
        if (closed) discard(reply) else queue += reply
    }

    fun poll(timeoutMs: Long): T? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    @Synchronized override fun close() {
        closed = true
        while (true) discard(queue.poll() ?: return)
    }
}
