package team.themoment.sdk.swagger

import io.swagger.v3.core.converter.AnnotatedType
import io.swagger.v3.core.converter.ModelConverter
import io.swagger.v3.core.converter.ModelConverters
import io.swagger.v3.core.util.Json
import io.swagger.v3.core.util.ModelCopy
import io.swagger.v3.oas.annotations.OpenAPIDefinition
import io.swagger.v3.oas.annotations.info.Info
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springdoc.core.customizers.OperationCustomizer
import org.springdoc.core.models.GroupedOpenApi
import org.springdoc.core.properties.SpringDocConfigProperties
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.KotlinDetector
import org.springframework.core.ResolvableType
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.http.HttpEntity
import org.springframework.http.HttpStatus
import org.springframework.web.method.HandlerMethod
import team.themoment.sdk.config.SwaggerProperties
import team.themoment.sdk.response.CommonApiResponse
import kotlin.reflect.jvm.kotlinFunction

@OpenAPIDefinition(
    info =
        Info(
            title = "API Documentation",
            description = "API Documentation",
            version = "v1",
        ),
)
@Configuration
class SwaggerConfig {
    private val swaggerProperties: SwaggerProperties
    private val springDocProperties: SpringDocConfigProperties?

    @Autowired
    constructor(swaggerProperties: SwaggerProperties, springDocProperties: SpringDocConfigProperties?) {
        this.swaggerProperties = swaggerProperties
        this.springDocProperties = springDocProperties
    }

    constructor(swaggerProperties: SwaggerProperties) : this(swaggerProperties, null)

    private val rawEnvelopeRef by lazy {
        springDocProperties?.let {
            ModelConverters
                .getInstance(it.isOpenapi31)
                .resolveAsResolvedSchema(AnnotatedType(CommonApiResponse::class.java).resolveAsRef(true))
                .schema.`$ref`
        }
    }

    @Bean
    fun operationCustomizer(): OperationCustomizer =
        OperationCustomizer { operation, handlerMethod ->
            val returnType = ResolvableType.forMethodParameter(handlerMethod.returnType)
            val bodyType =
                if (HttpEntity::class.java.isAssignableFrom(returnType.toClass())) {
                    returnType.`as`(HttpEntity::class.java).getGeneric(0)
                } else {
                    returnType
                }
            val returnsEnvelope = CommonApiResponse::class.java.isAssignableFrom(bodyType.toClass())
            val declaredResponses =
                (
                    AnnotatedElementUtils.findMergedRepeatableAnnotations(handlerMethod.beanType, ApiResponse::class.java) +
                        AnnotatedElementUtils.findMergedRepeatableAnnotations(handlerMethod.method, ApiResponse::class.java)
                ).associateBy { it.responseCode }
            val returnsEmptyEnvelope = returnsEnvelope && handlerMethod.hasNothingPayload()
            addResponseBodyWrapperSchemaExample(operation, returnsEnvelope, returnsEmptyEnvelope, declaredResponses)

            operation
        }

    @Bean
    fun groupedOpenApi(operationCustomizer: OperationCustomizer): GroupedOpenApi =
        GroupedOpenApi
            .builder()
            .group(swaggerProperties.group)
            .pathsToMatch(*swaggerProperties.pathsToMatch.toTypedArray())
            .addOperationCustomizer(operationCustomizer)
            .addOpenApiCustomizer(emptyEnvelopeCustomizer())
            .build()

    @Bean
    fun commonApiResponseModelConverter(): ModelConverter =
        ModelConverter { type, context, chain ->
            val schema = if (chain.hasNext()) chain.next().resolve(type, context, chain) else null
            val rawClass = type.type?.let { Json.mapper().constructType(it).rawClass }
            if (schema != null && rawClass == CommonApiResponse::class.java) {
                val envelope = schema.`$ref`?.substringAfterLast('/')?.let { context.definedModels[it] } ?: schema

                @Suppress("UNCHECKED_CAST")
                val status = envelope.properties?.get("status") as? Schema<String>
                status?.setEnum(HttpStatus.entries.map { it.toString() })
                val data = envelope.properties?.get("data")
                if (data != null) {
                    // NON_NULL makes data optional, including when its only possible value is null.
                    envelope.required = envelope.required?.filterNot { it == "data" }?.takeIf { it.isNotEmpty() }
                    if (!data.excludeNullValue()) envelope.properties.remove("data")
                }
            }
            schema
        }

    private fun HandlerMethod.hasNothingPayload(): Boolean {
        // Kotlin erases CommonApiResponse<Nothing> to the raw class in the JVM signature.
        if (!KotlinDetector.isKotlinType(method.declaringClass)) return false
        val declared = method.kotlinFunction?.returnType ?: return false
        val envelope = if (declared.classifier == CommonApiResponse::class) declared else declared.arguments.firstOrNull()?.type
        if (envelope?.classifier != CommonApiResponse::class) return false
        val payload = envelope.arguments.singleOrNull()?.type
        return payload?.classifier == Nothing::class
    }

    private fun addResponseBodyWrapperSchemaExample(
        operation: Operation,
        returnsEnvelope: Boolean,
        returnsEmptyEnvelope: Boolean,
        declaredResponses: Map<String, ApiResponse>,
    ) {
        operation.responses?.forEach { (responseCode, response) ->
            val status = responseCode.toIntOrNull()?.let(HttpStatus::resolve) ?: return@forEach
            if (status in setOf(HttpStatus.NO_CONTENT, HttpStatus.RESET_CONTENT, HttpStatus.NOT_MODIFIED)) {
                response.content = null
                return@forEach
            }
            val declaredContent = declaredResponses[responseCode]?.content.orEmpty()
            response.content?.forEach media@{ (contentType, mediaType) ->
                val declarations = declaredContent.filter { it.mediaType.isEmpty() || it.mediaType == contentType }
                if (declarations.any { it.schemaProperties.isNotEmpty() }) return@media
                val originalSchema = mediaType.schema ?: return@media
                if (originalSchema is WrappedResponseSchema) return@media
                val alreadyWrapped = returnsEnvelope || (originalSchema.`$ref` != null && originalSchema.`$ref` == rawEnvelopeRef)
                if (!status.is2xxSuccessful && !alreadyWrapped) return@media
                val hasExplicitSchema =
                    declarations.any {
                        val implementation = it.schema.implementation
                        (implementation != Void::class && implementation != CommonApiResponse::class) || it.schema.ref.isNotEmpty()
                    }
                val wrapper =
                    if (returnsEmptyEnvelope && !hasExplicitSchema) {
                        EmptyEnvelopeResponseSchema()
                    } else {
                        WrappedResponseSchema()
                    }
                mediaType.schema = wrapper.wrapSchema(originalSchema, status, alreadyWrapped)
            }
        }
    }

    // At this point springdoc has assembled the document, including schemas from application converters.
    @Bean
    fun emptyEnvelopeCustomizer(): OpenApiCustomizer =
        OpenApiCustomizer { document ->
            val components = document.components ?: return@OpenApiCustomizer
            document.paths
                ?.values
                .orEmpty()
                .asSequence()
                .flatMap { it.readOperations() }
                .flatMap { it.responses?.values.orEmpty() }
                .flatMap { it.content?.values.orEmpty() }
                .mapNotNull { it.schema as? EmptyEnvelopeResponseSchema }
                .forEach { wrapper ->
                    val base = wrapper.allOf.first()
                    wrapper.allOf[0] = components.withoutData(base)
                }
        }

    private fun Components.withoutData(base: Schema<*>): Schema<*> {
        val ref = base.`$ref`
        val refPrefix = "#/components/schemas/"
        if (ref != null && !ref.startsWith(refPrefix)) return base
        val source = if (ref == null) base else schemas?.get(ref.removePrefix(refPrefix)) ?: return base
        if (source.properties?.containsKey("data") != true) return base

        val empty = ModelCopy.deepCopy(source)
        empty.properties.remove("data")
        empty.required = empty.required?.filterNot { it == "data" }?.takeIf { it.isNotEmpty() }
        val stem = (ref?.removePrefix(refPrefix) ?: CommonApiResponse::class.java.simpleName) + "WithoutData"
        var name = stem
        var suffix = 2
        while (schemas?.get(name)?.let { it != empty } == true) name = stem + suffix++
        if (schemas?.containsKey(name) != true) addSchemas(name, empty)
        return (if (ref == null) Schema<Any>() else ModelCopy.deepCopy(base)).apply { `$ref` = refPrefix + name }
    }

    private fun WrappedResponseSchema.wrapSchema(
        originalSchema: Schema<*>,
        status: HttpStatus,
        alreadyWrapped: Boolean,
    ): Schema<*> =
        apply {
            required = listOf("status", "code", "message")
            addProperty(
                "status",
                StringSchema().apply {
                    setEnum(HttpStatus.entries.map { it.toString() })
                    example = status.toString()
                },
            )
            addProperty("code", IntegerSchema().example(status.value()))
            if (alreadyWrapped) {
                // Keep the resolved generic data schema and response-specific message.
                addAllOfItem(originalSchema)
            } else {
                addProperty("message", StringSchema().example(status.reasonPhrase))
                addProperty("data", originalSchema)
            }
        }

    private fun Schema<*>.excludeNullValue(): Boolean {
        if (type == "null" || types == setOf("null")) return false
        nullable = null
        types = types?.filterNot { it == "null" }?.toMutableSet()
        oneOf?.let { alternatives ->
            oneOf = alternatives.filter { it.excludeNullValue() }
            if (oneOf.isEmpty()) return false
        }
        anyOf?.let { alternatives ->
            anyOf = alternatives.filter { it.excludeNullValue() }
            if (anyOf.isEmpty()) return false
        }
        return true
    }

    private open class WrappedResponseSchema : ObjectSchema()

    private class EmptyEnvelopeResponseSchema : WrappedResponseSchema()
}
