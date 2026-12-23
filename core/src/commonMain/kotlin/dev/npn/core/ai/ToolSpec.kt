package dev.npn.core.ai

import dev.npn.core.util.NpnJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialInfo
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A tool as a request offers it to the model; [parameters] is the JSON Schema of its arguments. */
internal data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
) {
    /** The names of its arguments. */
    val arguments: Set<String> get() = parameters.obj("properties").orEmpty().keys

    /** Characters it adds to a request, the JSON it is wrapped in included. */
    val chars: Int get() = WRAPPING_CHARS + name.length + description.length + parameters.toString().length

    private companion object {
        /** `{"type":"function","function":{"name":"","description":"","parameters":}}` */
        const val WRAPPING_CHARS = 75
    }
}

/** What a tool's argument is for, as the model is told it. */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
internal annotation class ToolArgument(
    val description: String,
)

/** Something the model can ask the app to run. */
internal interface AiTool {
    val spec: ToolSpec

    /** Runs it on the arguments the model wrote; a throw is reported to the model as the result. */
    suspend fun call(argsJson: String): String
}

/**
 * An [AiTool] whose arguments are the serializable class [A]: its [ToolSpec] is read off that
 * class's serializer, so what the model is told and what is decoded cannot differ. An argument with
 * a default is optional.
 */
internal abstract class TypedTool<A>(
    private val argsSerializer: KSerializer<A>,
    name: String,
    description: String,
) : AiTool {
    final override val spec = ToolSpec(name, description, parametersOf(argsSerializer.descriptor))

    abstract suspend fun execute(args: A): String

    final override suspend fun call(argsJson: String): String =
        execute(NpnJson.Lenient.decodeFromString(argsSerializer, argsJson.ifBlank { "{}" }))
}

@OptIn(ExperimentalSerializationApi::class)
private fun parametersOf(args: SerialDescriptor): JsonObject =
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            for (index in 0 until args.elementsCount) {
                putJsonObject(args.getElementName(index)) {
                    put("type", jsonType(args.getElementDescriptor(index)))
                    args
                        .getElementAnnotations(index)
                        .filterIsInstance<ToolArgument>()
                        .firstOrNull()
                        ?.let { put("description", it.description) }
                }
            }
        }
        putJsonArray("required") {
            for (index in 0 until args.elementsCount) {
                if (!args.isElementOptional(
                        index,
                    )
                ) {
                    add(args.getElementName(index))
                }
            }
        }
    }

/** The JSON Schema type of one argument. Only the kinds the tools use; another is a mistake in the tool. */
@OptIn(ExperimentalSerializationApi::class)
private fun jsonType(argument: SerialDescriptor): String =
    checkNotNull(JSON_TYPES[argument.kind]) { "A tool argument cannot be a ${argument.kind}" }

@OptIn(ExperimentalSerializationApi::class)
private val JSON_TYPES: Map<SerialKind, String> =
    mapOf(
        PrimitiveKind.STRING to "string",
        PrimitiveKind.INT to "integer",
        PrimitiveKind.LONG to "integer",
        PrimitiveKind.BOOLEAN to "boolean",
    )
