package dev.sightline.game

import kotlin.math.sqrt

class Outfit(private val shirt: FloatArray, private val pants: FloatArray) {
    private fun similarity(a: FloatArray,b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += sqrt(a[i]*b[i])
        return sum
    }
    fun compare(other: Outfit) = .65f*similarity(shirt,other.shirt) + .35f*similarity(pants,other.pants)

    companion object {
        fun read(pose: Pose, image: Pixels): Outfit? {
            val shoulder = pose.shoulders ?: return null
            val hip = pose.hips ?: return null
            val thigh = pose.thigh ?: return null
            if (pose.scale < 36) return null
            return Outfit(
                image.histogram(shoulder.towards(hip,.46f),pose.scale*.16f) ?: return null,
                image.histogram(hip.towards(thigh,.52f),pose.scale*.12f) ?: return null
            )
        }
    }
}

// Only in memory. No photos, face templates, network requests or disk writes.
data class Gallery(val players: List<List<Outfit>> = emptyList(), val pending: List<Outfit> = emptyList()) {
    val nextView get() = listOf("front","left","back","right")[pending.size]

    fun add(view: Outfit): Gallery {
        if (players.size >= 8) return this
        val views = pending + view
        return if (views.size == 4) Gallery(players + listOf(views)) else copy(pending = views)
    }

    fun identify(query: Outfit): Int? {
        val scores = players.map { views -> views.maxOf { it.compare(query) } }
        val index = scores.indices.maxByOrNull { scores[it] } ?: return null
        if (scores[index] < .76f || scores.indices.any { it != index && scores[index]-scores[it] < .1f })
            return null
        return index
    }
}
