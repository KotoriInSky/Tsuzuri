package io.github.kotoriinsky.tsuzuri.capture.engine

import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ObjectWalkTest {
    private open class Node(@JvmField var a: Any? = null, @JvmField var b: Any? = null)
    private class Child(x: Any?) : Node(x)

    private fun strings(vararg roots: Any, open: (Any) -> Boolean = { true }): List<String> = buildList {
        ObjectWalk.walk(roots.toList()) { if (it is String) add(it); it !is String && open(it) }
    }

    @Test fun `不认名字也能找到里层的路径，近的在前`() {
        assertEquals(listOf("near", "far"), strings(Node(Node(Node("far")), "near")))
    }

    @Test fun `父类里的字段、弱引用、短列表与数组都看`() {
        assertEquals(setOf("1", "2", "3", "4"), strings(Child(listOf("1", WeakReference(Node("2")), arrayOf<Any?>("3", null), mapOf("k" to "4")))).toSet())
    }

    @Test fun `长列表不展开，指定的对象不往里看`() {
        assertEquals(emptyList(), strings(Node(List(9) { "$it" })))
        assertEquals(listOf("b"), strings(Node(Child("a"), "b")) { it !is Child })
    }

    @Test fun `互相引用不会转圈，数量有上限`() {
        val a = Node(); a.a = Node(a, "x")
        assertEquals(listOf("x"), strings(a))
        var visited = 0
        fun tree(depth: Int): Node = Node(if (depth == 0) null else List(8) { tree(depth - 1) })
        ObjectWalk.walk(listOf(tree(4))) { visited++; true }
        assertTrue(visited in 1000..2000, "看了 $visited 个")
    }

    @Test fun `取消后立刻停下`() {
        var visited = 0
        ObjectWalk.walk(listOf(Node("a", "b")), { visited >= 1 }) { visited++; true }
        assertEquals(1, visited)
    }

    @Test fun `认出本地路径`() {
        assertEquals("/data/user/0/a/x.gif", LocalPaths.of("/data/user/0/a/x.gif"))
        assertEquals("/storage/emulated/0/图 1+2.gif", LocalPaths.of("file:///storage/emulated/0/%E5%9B%BE%201+2.gif"))
        for (no in listOf("", "https://a.b/data/x.gif", "/system/x", "data/x.gif", "/data/a\n/data/b", "file://%zz/data/x")) assertEquals(null, LocalPaths.of(no), no)
    }

    @Test fun `打开的文件只看数据文件`() {
        for (yes in listOf("/data/user/0/a/cache/ab12.0", "/storage/emulated/0/a.gif", "/data/user/0/a/cache/x (deleted)")) assertTrue(LocalPaths.isData(yes), yes)
        for (no in listOf("socket:[123]", "anon_inode:[eventpoll]", "/dev/null", "/data/app/~~x==/base.apk", "/data/user/0/a/databases/m.db-wal")) assertTrue(!LocalPaths.isData(no), no)
    }

    @Test fun `映射的文件只看从头映射的数据文件`() {
        val maps = """
            |7a0000000000-7a0000010000 r--p 00000000 fe:2d 4242                       /data/user/0/a/cache/image cache/ab12.0
            |7a0000010000-7a0000020000 r--p 00010000 fe:2d 4242                       /data/user/0/a/cache/image cache/ab12.0
            |7a0000020000-7a0000030000 r-xp 00000000 fe:2d 77                         /data/app/x/lib/arm64/liba.so
            |7a0000030000-7a0000040000 r--s 00000000 fe:2d 78                         /data/app/x/base.apk
            |7a0000040000-7a0000050000 r--s 00000000 fe:2d 79                         /data/user/0/a/cache/gone (deleted)
            |7a0000050000-7a0000060000 rw-p 00000000 00:00 0                          [anon:scudo]
            |7a0000060000-7a0000070000 rw-p 00000000 00:00 0
            |7a0000070000-7a0000080000 r--s 00000000 00:3a 80                         /storage/emulated/0/b.gif
        """.trimMargin().lineSequence()
        assertEquals(listOf("/data/user/0/a/cache/image cache/ab12.0", "/storage/emulated/0/b.gif"), LocalPaths.mapped(maps))
    }
}
