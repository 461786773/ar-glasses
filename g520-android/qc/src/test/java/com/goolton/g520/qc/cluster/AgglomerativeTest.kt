package com.goolton.g520.qc.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgglomerativeTest {

    @Test
    fun `similar vectors merge`() {
        val vectors = listOf(
            floatArrayOf(1f, 0f),
            floatArrayOf(0.99f, 0.1f),
            floatArrayOf(0f, 1f),
        )
        val labels = Agglomerative.cluster(vectors, 0.1f)
        assertEquals(labels[0], labels[1])
        assertTrue(labels[0] != labels[2])
    }

    @Test
    fun `tight threshold keeps everything separate`() {
        val vectors = listOf(
            floatArrayOf(1f, 0f),
            floatArrayOf(0.99f, 0.1f),
            floatArrayOf(0f, 1f),
        )
        val labels = Agglomerative.cluster(vectors, 0.001f)
        assertEquals(3, labels.toSet().size)
    }

    @Test
    fun `identical vectors collapse into one cluster`() {
        val v = floatArrayOf(0.3f, 0.4f, 0.5f)
        val labels = Agglomerative.cluster(listOf(v, v.copyOf(), v.copyOf()), 0.01f)
        assertEquals(1, labels.toSet().size)
    }

    @Test
    fun `orthogonal vectors stay apart at any sane threshold`() {
        val labels = Agglomerative.cluster(
            listOf(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)),
            0.5f,
        )
        assertTrue(labels[0] != labels[1])
    }

    @Test
    fun `empty and single inputs are handled`() {
        assertEquals(0, Agglomerative.cluster(emptyList(), 0.1f).size)
        val single = Agglomerative.cluster(listOf(floatArrayOf(1f, 2f, 3f)), 0.1f)
        assertEquals(1, single.size)
        assertEquals(0, single[0])
    }

    @Test
    fun `average linkage avoids single link chaining`() {
        // A≈B、B≈C，但 A 与 C 完全相反：单链接会并成一组，平均链接不会
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(1f, 1f)
        val c = floatArrayOf(0f, 1f)
        val labels = Agglomerative.cluster(listOf(a, b, c), 0.45f)
        // a-b 距离约 0.293，b-c 约 0.293，a-c 距离 1.0（平均后约 0.646 > 0.45）
        assertEquals(2, labels.toSet().size)
    }

    @Test
    fun `distance is symmetric and matches cosine`() {
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0f, 1f)
        assertEquals(1f, Agglomerative.distance(a, b), 1e-6f)
        assertEquals(Agglomerative.distance(a, b), Agglomerative.distance(b, a), 1e-6f)
    }
}
