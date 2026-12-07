package team.themoment.sdk.swagger

import io.swagger.v3.core.converter.AnnotatedType
import io.swagger.v3.core.converter.ModelConverter
import io.swagger.v3.core.converter.ModelConverters
import io.swagger.v3.core.converter.ResolvedSchema
import io.swagger.v3.core.util.Json
import io.swagger.v3.oas.annotations.OpenAPIDefinition
import io.swagger.v3.oas.annotations.info.Info
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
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
class SwaggerConfig(
    private val swaggerProperties: SwaggerProperties,
) {
    @Autowired(required = false)
    private var springDocProperties: SpringDocConfigProperties? = null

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
        val commonResponse =
            ModelConverters
                .getInstance(springDocProperties?.isOpenapi31 ?: true)
                .resolveAsResolvedSchema(AnnotatedType(CommonApiResponse::class.java).resolveAsRef(true))
        val commonResponseRef = commonResponse.schema.`$ref`
        val emptyEnvelope = if (returnsEmptyEnvelope) commonResponse.withoutDataIfPresent() else null
        operation.responses?.forEach { (responseCode, response) ->
            val status = responseCode.toIntOrNull()?.let(HttpStatus::resolve) ?: return@forEach
            if (status in setOf(HttpStatus.NO_CONTENT, HttpStatus.RESET_CONTENT, HttpStatus.NOT_MODIFIED)) {
                response.content = null
                return@forEach
            }
            val declaredContent = declaredResponses[responseCode]?.content.orEmpty()
            response.content?.forEach media@{ (contentType, mediaType) ->
                val explicitlyDefined =
                    declaredContent.any {
                        it.schemaProperties.isNotEmpty() && (it.mediaType.isEmpty() || it.mediaType == contentType)
                    }
                if (explicitlyDefined) return@media
                val originalSchema = mediaType.schema ?: return@media
                if (originalSchema is WrappedResponseSchema) return@media
                val usesCommonResponse = originalSchema.`$ref` != null && originalSchema.`$ref` == commonResponseRef
                val alreadyWrapped = returnsEnvelope || usesCommonResponse
                if (!status.is2xxSuccessful && !alreadyWrapped) return@media
                val base = if (usesCommonResponse && emptyEnvelope != null) emptyEnvelope else originalSchema
                mediaType.schema = wrapSchema(base, status, alreadyWrapped)
            }
        }
    }

    private fun ResolvedSchema.withoutDataIfPresent(): Schema<*>? {
        val name = schema.`$ref`?.substringAfterLast('/') ?: return null
        val fields = referencedSchemas[name]?.properties ?: return null
        if ("data" !in fields) return null
        // Keep the shared component for other responses whose payload type is unknown.
        return ObjectSchema().apply { properties = fields - "data" }
    }

    private fun wrapSchema(
        originalSchema: Schema<*>,
        status: HttpStatus,
        alreadyWrapped: Boolean,
    ): Schema<*> =
        WrappedResponseSchema().apply {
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

    private class WrappedResponseSchema : ObjectSchema()
}
