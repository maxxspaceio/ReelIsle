package dev.reelisle.ai

/**
 * Gate between raw zero-shot scores and stored classification suggestions.
 *
 * Confidence from [ClipEngine.classify] is a temperature softmax over the
 * offered categories — purely relative. With 10 categories a uniform
 * distribution gives every category confidence 0.10, so filtering on
 * confidence alone (the old `>= 0.08` top-3) suggested three categories
 * even for images unrelated to all of them: a forced guess.
 *
 * The main gate is therefore the absolute CLIP cosine similarity. The
 * model is the same Chinese-CLIP ViT-B/16 Xenova ONNX int8 pack PicNest
 * measured locally: relevant images score roughly 0.35–0.42, unrelated
 * ones 0.29–0.35, and PicNest's fix adopted 0.34 as the absolute floor
 * (upper edge of the unrelated band). Below it, no suggestion is stored
 * at all — better no label than a wrong label.
 *
 * The floor alone is not enough: noise/solid-colour images score
 * 0.37–0.39 against every category with this model, clearing the floor
 * while matching nothing. What separates them is standout: the top
 * score's z = (top1 − mean) / std over all categories. Measured here
 * with the averaged prompt sentences: nine real sample photos
 * z = 2.13–2.77, synthetic noise z = 1.56, solid grey z = 1.69.
 * PicNest adopted z >= 1.7 for the same model; the same threshold
 * blocks both synthetic cases with margin under every real sample.
 * The relative-confidence filter stays as a secondary trim among
 * categories that clear both gates.
 */
object SuggestionGate {
    /** Absolute cosine floor; similarity below this never suggests. */
    const val SIMILARITY_FLOOR = 0.34

    /** Minimum standout of the top score over the category distribution. */
    const val MIN_TOP_Z = 1.7

    /** Secondary relative-confidence trim (softmax over categories). */
    const val MIN_CONFIDENCE = 0.08

    const val MAX_SUGGESTIONS = 3

    /**
     * Pick suggestions from classify() output — (label, confidence,
     * similarity) sorted by confidence descending. Pure function so the
     * threshold behaviour is unit-testable without the model.
     */
    fun select(
        scored: List<Triple<String, Double, Double>>,
    ): List<Triple<String, Double, Double>> {
        if (scored.isEmpty() || scored.first().third < SIMILARITY_FLOOR) return emptyList()
        if (scored.size >= 3) {
            val sims = scored.map { it.third }
            val mean = sims.average()
            val std = kotlin.math.sqrt(sims.sumOf { (it - mean) * (it - mean) } / sims.size)
            // No standout (including a perfectly uniform distribution):
            // the image matches everything equally, i.e. nothing.
            if (std <= 0.0 || (sims.max() - mean) / std < MIN_TOP_Z) return emptyList()
        }
        return scored
            .filter { it.third >= SIMILARITY_FLOOR && it.second >= MIN_CONFIDENCE }
            .take(MAX_SUGGESTIONS)
    }
}

/**
 * Mean of prompt embeddings, renormalized to unit length. Each category
 * is described by several prompt sentences; averaging their text vectors
 * (as PicNest does for the same model) gives a category vector that
 * matches the category semantics instead of one phrasing's quirks.
 */
fun averageNormalizedEmbeddings(embeddings: List<FloatArray>): FloatArray {
    require(embeddings.isNotEmpty()) { "no embeddings to average" }
    val dim = embeddings[0].size
    val avg = FloatArray(dim)
    for (emb in embeddings) {
        require(emb.size == dim) { "embedding dimension mismatch" }
        for (i in 0 until dim) avg[i] += emb[i] / embeddings.size
    }
    return AiStore.normalize(avg)
}
