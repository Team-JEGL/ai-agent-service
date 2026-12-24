package com.github.teamjegl.ai.agent.dialogue

import com.github.teamjegl.ai.agent.AgentProperties
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path

/** The conversational surface of one AI character. Loaded from the private persona file, never from the repo. */
data class Persona(
    val key: String,
    val displayName: String,
    val verbalTics: List<String>,
    val moods: List<String>,
    val flaws: Set<AllowedFlaw>,
)

class PersonaFileInvalid(
    message: String,
) : IllegalStateException(message)

/**
 * Personas injected from `ai.agent.info-desk.personas-path`. The AI user settings are private operating data, so
 * the file lives outside the repository and is mounted per environment; tests use fake characters only. With no
 * path configured the catalog is empty and no keeper can answer.
 *
 * Loading fails closed: an unknown field, a malformed value or a flaw outside [AllowedFlaw] — in particular any
 * [ForbiddenFlaw] — stops startup. Error messages name the persona key and the rule, never the file's contents.
 */
@Component
class PersonaCatalog(
    properties: AgentProperties,
    mapper: JsonMapper,
) {
    private val personas: Map<String, Persona> =
        properties.infoDesk.personasPath
            .takeIf { it.isNotBlank() }
            ?.let { parse(mapper.readTree(Files.readAllBytes(Path.of(it)))) }
            .orEmpty()

    fun find(key: String): Persona? = personas[key]

    val keys: Set<String> get() = personas.keys

    companion object {
        private val KEY = Regex("[a-z0-9][a-z0-9-]{0,63}")
        private const val MAX_NAME = 40
        private const val MAX_PHRASES = 10
        private const val MAX_PHRASE = 40
        private val FIELDS = setOf("key", "displayName", "verbalTics", "moods", "flaws")

        fun parse(root: JsonNode): Map<String, Persona> {
            val list = root.get("personas")?.takeIf { root.isObject && root.propertyNames().all { it == "personas" } }
            if (list == null || !list.isArray) throw PersonaFileInvalid("persona file must be an object with a personas array")
            val personas = (0 until list.size()).map { persona(list.get(it), it) }
            val duplicate = personas.groupBy { it.key }.filterValues { it.size > 1 }.keys
            if (duplicate.isNotEmpty()) throw PersonaFileInvalid("duplicate persona key: ${duplicate.first()}")
            return personas.associateBy { it.key }
        }

        private fun persona(
            node: JsonNode,
            index: Int,
        ): Persona {
            val key =
                node
                    .get("key")
                    ?.takeIf { it.isString }
                    ?.asString()
                    ?.takeIf(KEY::matches)
            val label = key ?: "#$index"
            if (!node.isObject || key == null) throw PersonaFileInvalid("persona $label: invalid key")
            node.propertyNames().firstOrNull { it !in FIELDS }?.let {
                throw PersonaFileInvalid("persona $label: unknown field $it")
            }
            val name =
                text(node.get("displayName"), MAX_NAME) ?: throw PersonaFileInvalid("persona $label: invalid displayName")
            return Persona(
                key = key,
                displayName = name,
                verbalTics = phrases(node.get("verbalTics"), label, "verbalTics"),
                moods = phrases(node.get("moods"), label, "moods"),
                flaws = phrases(node.get("flaws"), label, "flaws").map { flaw(it, label) }.toSet(),
            )
        }

        private fun flaw(
            name: String,
            label: String,
        ): AllowedFlaw {
            if (ForbiddenFlaw.entries.any { it.name == name }) {
                throw PersonaFileInvalid("persona $label: forbidden flaw $name (Duet-D04)")
            }
            return AllowedFlaw.entries.firstOrNull { it.name == name }
                ?: throw PersonaFileInvalid("persona $label: unknown flaw")
        }

        private fun phrases(
            node: JsonNode?,
            label: String,
            field: String,
        ): List<String> {
            if (node == null || node.isNull) return emptyList()
            val fits = node.isArray && node.size() <= MAX_PHRASES
            val values =
                if (fits) {
                    (0 until node.size()).map { text(node.get(it), MAX_PHRASE) }
                } else {
                    null
                }
            if (values == null || values.any { it == null }) throw PersonaFileInvalid("persona $label: invalid $field")
            return values.filterNotNull()
        }

        private fun text(
            node: JsonNode?,
            max: Int,
        ): String? =
            node
                ?.takeIf { it.isString }
                ?.asString()
                ?.takeIf { it.isNotBlank() && it.codePointCount(0, it.length) <= max && it.none(Char::isISOControl) }
    }
}
