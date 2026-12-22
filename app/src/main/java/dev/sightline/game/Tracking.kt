package dev.sightline.game

fun rangeMeters(focalPixels: Float, markerCm: Int, edgePixels: Float): Float {
    require(focalPixels > 0 && markerCm > 0 && edgePixels > 0)
    return focalPixels * markerCm / (100f * edgePixels)
}

class Confirmation {
    private var previous = emptySet<Int>()
    fun accept(ids: Set<Int>): Set<Int> {
        val confirmed = previous intersect ids
        previous = ids.toSet()
        return confirmed
    }
}
