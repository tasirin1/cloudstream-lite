package com.lagradost.cloudstream3.utils

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.json
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.serializer
import kotlinx.serialization.serializerOrNull
import kotlin.reflect.KClass

@OptIn(ExperimentalSerializationApi::class, InternalSerializationApi::class)
object AppUtils {
    /** Any object as a JSON string */
    fun Any.toJson(): String {
        if (this is String) return this
        return toJsonLiteral()
    }

    /** Sometimes we want to encode as JSON even if it is already a String. */
    @InternalAPI
    fun Any.toJsonLiteral(): String {
        // @Serializable generates a serializer at compile time; contextual serializers are
        // registered manually in serializersModule, we need both to support all cases
        val serializer =
            this::class.serializerOrNull() ?: json.serializersModule.getContextual(this::class)
        return if (serializer != null) {
            try {
                @Suppress("UNCHECKED_CAST")
                json.encodeToString(serializer as KSerializer<Any>, this)
            } catch (e: SerializationException) {
                logError(e)
                mapper.writeValueAsString(this)
            } catch (e: StackOverflowError) {
                // Audit-29 C#6: a cyclic/deep object graph
                // overflowed the encoder and crashed the
                // caller; surface it as a serialization
                // failure like the parse side does.
                throw SerializationException("Object graph too deep to encode", e)
            }
        } else {
            try {
                mapper.writeValueAsString(this)
            } catch (e: StackOverflowError) {
                throw SerializationException("Object graph too deep to encode", e)
            }
        }
    }

    // Audit-27 (Sedang): deeply nested JSON ([[[...]]])
    // recursed kotlinx/Jackson into StackOverflowError,
    // which tryParseJson (catching only Exception) let
    // crash the caller. Bound nesting up front with a
    // string-aware scan, and convert any residual
    // overflow into a parse failure.
    private fun checkJsonDepth(value: String) {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in value) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '[', '{' -> {
                    if (++depth > 512) {
                        throw SerializationException(
                            "JSON nesting exceeds 512"
                        )
                    }
                }
                // Audit-29 C#6: clamp at zero — leading
                // closers in malformed JSON drove depth
                // negative and bought extra nesting budget.
                ']', '}' -> if (depth > 0) depth--
            }
        }
    }

    @InternalAPI
    fun <T : Any> parseJson(value: String, kClass: KClass<T>): T {
        // Audit-30 C#11: depth was bounded, size was not —
        // a 100 MB page body decoded into an object graph
        // several times larger (twice, when the Jackson
        // fallback re-parsed after a kotlinx failure).
        if (value.length > 32_000_000) {
            throw SerializationException("JSON input too large")
        }
        checkJsonDepth(value)
        val serializer = kClass.serializerOrNull() ?: json.serializersModule.getContextual(kClass)
        if (serializer != null) {
            try {
                return json.decodeFromString(serializer, value)
            } catch (e: SerializationException) {
                logError(e)
            } catch (e: StackOverflowError) {
                throw SerializationException("JSON nesting too deep", e)
            }
        }

        return try {
            mapper.readValue(value, kClass.java)
        } catch (e: StackOverflowError) {
            throw SerializationException("JSON nesting too deep", e)
        }
    }

    // This is inlined code and can easily cause breakage in extensions!
    // Watch out when editing this to make sure stable also supports all inlined code!
    inline fun <reified T : Any> parseJson(value: String): T {
        // Audit-29 C#6: the reified overload skipped the
        // depth bound the KClass overload has, so deeply
        // nested JSON reached the recursive decoder. The
        // scan is duplicated inline on purpose: inlined
        // code must not call new library functions.
        // Audit-30 C#11: inline-safe size bound (see the
        // KClass overload).
        if (value.length > 32_000_000) {
            throw SerializationException("JSON input too large")
        }
        run {
            var depth = 0
            var inString = false
            var escaped = false
            for (c in value) {
                if (inString) {
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inString = false
                    }
                } else when (c) {
                    '"' -> inString = true
                    '[', '{' -> {
                        if (++depth > 512) {
                            throw SerializationException(
                                "JSON nesting exceeds 512"
                            )
                        }
                    }
                    ']', '}' -> if (depth > 0) depth--
                }
            }
        }
        // @Serializable generates a serializer at compile time; contextual serializers are
        // registered manually in serializersModule, we need both to support all cases
        val serializer = runCatching { serializer<T>() }
            .recoverCatching { json.serializersModule.getContextual(T::class) }
            .getOrNull()

        // Prefer Kotlin Serialization over Jackson
        if (serializer != null) {
            try {
                return json.decodeFromString(serializer, value)
            } catch (e: SerializationException) {
                logError(e)
            } catch (e: StackOverflowError) {
                // Audit-27 (Sedang): nested-JSON overflow is
                // a parse failure, not a crash. (Inline-safe:
                // no new library calls from inlined code.)
                throw SerializationException("JSON nesting too deep", e)
            } catch (e: Error) { throw e } catch (_: Throwable) {
                // Pass, the above code will trigger a NoSuchMethodError on stable due to our previously undefined json variable
            }
        }

        return try {
            mapper.readValue(value)
        } catch (e: StackOverflowError) {
            throw SerializationException("JSON nesting too deep", e)
        }
    }

    @Deprecated(
        "This overload was only ever used for BasePlugin.Manifest which has since been migrated. " +
                "No other code should be using this. Use reader.readText() and call parseJson(String) instead.",
        level = DeprecationLevel.ERROR,
        replaceWith = ReplaceWith("parseJson<T>(reader.readText())")
    )
    inline fun <reified T> parseJson(reader: java.io.Reader, valueType: Class<T>): T {
        // Reader-based parsing has no kotlinx equivalent, fall back to Jackson
        return mapper.readValue(reader, valueType)
    }

    inline fun <reified T> tryParseJson(value: String?): T? {
        return try {
            parseJson(value ?: return null)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            // Audit-27 (Sedang): see parseJson.
            null
        }
    }
}
