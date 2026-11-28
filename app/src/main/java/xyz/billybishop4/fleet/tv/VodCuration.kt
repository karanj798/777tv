package xyz.billybishop4.fleet.tv

import java.util.Locale
import org.json.JSONObject

internal enum class VodCategoryGroup(val label: String) {
    HINDI("Hindi"),
    SOUTH("Tamil & South Hindi Dubbed"),
    ENGLISH("English"),
    HIDDEN("Hidden");

    companion object {
        val visible = listOf(HINDI, SOUTH, ENGLISH)
        fun decode(value: String?): VodCategoryGroup? = entries.firstOrNull { it.name == value }
    }
}

internal fun suggestedVodGroup(category: VodCategory): VodCategoryGroup {
    fun classify(value: String): VodCategoryGroup? {
        val tokens = value.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        val words = tokens.toSet()
        val hindi = "hindi" in words
        val tamil = "tamil" in words
        val english = "english" in words
        val hindiDubbed = tokens.zipWithNext().any { (before, after) ->
            before == "hindi" && after in setOf("dub", "dubbed") || before in setOf("dub", "dubbed") && after == "hindi"
        } || tokens.windowed(3).any { it == listOf("dubbed", "in", "hindi") }
        val south = words.any { it in setOf("south", "tollywood", "telugu", "malayalam", "kannada") }
        val otherLanguage = words.any { it in setOf(
            "telugu", "malayalam", "kannada", "punjabi", "gujarati", "bengali", "marathi", "urdu",
            "spanish", "french", "german", "arabic", "portuguese", "turkish", "korean", "chinese", "japanese",
        ) }
        return when {
            hindiDubbed && (tamil || south) -> VodCategoryGroup.SOUTH
            hindiDubbed -> VodCategoryGroup.HINDI
            otherLanguage || listOf(hindi, tamil, english).count { it } > 1 -> VodCategoryGroup.HIDDEN
            tamil -> VodCategoryGroup.SOUTH
            hindi -> VodCategoryGroup.HINDI
            english -> VodCategoryGroup.ENGLISH
            else -> null
        }
    }
    return classify(category.title) ?: classify(category.alias) ?: VodCategoryGroup.HIDDEN
}

internal fun curatedVodCategories(
    categories: List<VodCategory>,
    group: VodCategoryGroup,
    overrides: Map<String, VodCategoryGroup>,
): List<VodCategory> = categories.filter { (overrides[it.id] ?: suggestedVodGroup(it)) == group }

internal fun decodeVodCategoryGroups(json: JSONObject): Map<String, Map<String, VodCategoryGroup>> =
    json.keys().asSequence().mapNotNull { providerId ->
        val saved = json.optJSONObject(providerId) ?: return@mapNotNull null
        val groups = saved.keys().asSequence().mapNotNull { categoryId ->
            VodCategoryGroup.decode(saved.optString(categoryId))?.let { categoryId to it }
        }.toMap()
        groups.takeIf { it.isNotEmpty() }?.let { providerId to it }
    }.toMap()

internal fun encodeVodCategoryGroups(groups: Map<String, Map<String, VodCategoryGroup>>): JSONObject =
    JSONObject().apply {
        groups.forEach { (providerId, assignments) ->
            if (assignments.isNotEmpty()) put(providerId, JSONObject().apply {
                assignments.forEach { (categoryId, group) -> put(categoryId, group.name) }
            })
        }
    }
