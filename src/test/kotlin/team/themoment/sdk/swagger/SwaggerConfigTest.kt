package team.themoment.sdk.swagger

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.swagger.v3.core.converter.AnnotatedType
import io.swagger.v3.core.converter.ModelConverter
import io.swagger.v3.core.converter.ModelConverterContextImpl
import io.swagger.v3.oas.annotations.media.SchemaProperty
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.method.HandlerMethod
import team.themoment.sdk.config.SwaggerProperties
import team.themoment.sdk.response.CommonApiResponse
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Type
import io.swagger.v3.oas.annotations.media.Content as DocumentedContent
import io.swagger.v3.oas.annotations.responses.ApiResponse as DocumentedResponse

class SwaggerConfigTest :
    DescribeSpec({
        val customizer = SwaggerConfig(SwaggerProperties()).operationCustomizer()
        val mapper = JsonMapper.builder().build()

        fun customize(
            operation: Operation,
            method: String = "plain",
        ) {
            customizer.customize(operation, HandlerMethod(SchemaTestController(), SchemaTestController::class.java.getMethod(method)))
        }

        describe("OpenAPI 공통 응답 스키마") {
            context("컨트롤러가 일반 객체나 컬렉션을 반환하면") {
                for (status in listOf(HttpStatus.OK, HttpStatus.CREATED, HttpStatus.ACCEPTED)) {
                    it("${status.value()} 응답 예시는 직렬화된 공통 응답과 일치한다") {
                        val payload = Schema<Any>().type("object").addProperty("name", Schema<String>().type("string"))
                        val operation = operation(status.value().toString(), payload)

                        customize(operation)

                        val schema = schema(operation, status.value().toString())
                        val json = mapper.valueToTree<JsonNode>(CommonApiResponse(status, status.value(), status.reasonPhrase, "sample"))
                        schema.properties["status"]?.example shouldBe json["status"].asString()
                        schema.properties["code"]?.example shouldBe json["code"].asInt()
                        schema.properties["message"]?.example shouldBe json["message"].asString()
                        schema.properties["data"] shouldBeSameInstanceAs payload
                        schema.type shouldBe "object"
                        schema.required.orEmpty() shouldNotContain "data"
                    }
                }

                it("빈 공통 응답의 목록도 data에 담는다") {
                    val array = Schema<Any>().type("array")
                    val operation = operation("200", array)

                    customize(operation, "collection")

                    schema(operation, "200").properties["data"] shouldBeSameInstanceAs array
                }

                it("공통 응답과 필드가 같은 DTO도 data에 담는다") {
                    val original =
                        Schema<Any>()
                            .type("object")
                            .addProperty("status", Schema<String>().example("OK"))
                            .addProperty("code", Schema<Int>().example(200))
                            .addProperty("message", Schema<String>().example("upstream"))
                    val operation = operation("200", original)

                    customize(operation)

                    schema(operation, "200").properties["data"] shouldBeSameInstanceAs original
                }

                it("공통 응답과 이름이 비슷한 DTO도 data에 담는다") {
                    val original = Schema<Any>().`$ref`("#/components/schemas/CommonApiResponseDto")
                    val operation = operation("200", original)

                    customize(operation)

                    schema(operation, "200").properties["data"] shouldBeSameInstanceAs original
                }
            }

            context("컨트롤러가 공통 응답을 반환하면") {
                for (status in listOf(HttpStatus.OK, HttpStatus.CREATED, HttpStatus.ACCEPTED, HttpStatus.BAD_REQUEST)) {
                    it("${status.value()} 응답의 제네릭 참조를 유지한다") {
                        val original = Schema<Any>().`$ref`("#/components/schemas/RenamedEnvelope")
                        val operation = operation(status.value().toString(), original)

                        customize(operation, "wrapped")

                        val schema = schema(operation, status.value().toString())
                        containsSchema(schema, original) shouldBe true
                        schema.properties?.get("data") shouldBe null
                        schema.properties["status"]?.example shouldBe status.toString()
                        schema.properties["code"]?.example shouldBe status.value()
                    }
                }

                it("ResponseEntity 안의 제네릭 참조를 유지한다") {
                    val original = Schema<Any>().`$ref`("#/components/schemas/RenamedEnvelope")
                    val operation = operation("202", original)

                    customize(operation, "entity")

                    val schema = schema(operation, "202")
                    containsSchema(schema, original) shouldBe true
                    schema.properties?.get("data") shouldBe null
                }

                it("인라인 스키마의 데이터와 메시지를 유지한다") {
                    val payload = Schema<Any>().`$ref`("#/components/schemas/SampleBody")
                    val original =
                        Schema<Any>()
                            .type("object")
                            .addProperty("status", Schema<String>().example("200 OK"))
                            .addProperty("code", Schema<Int>().example(200))
                            .addProperty("message", Schema<String>().example("생성되었습니다."))
                            .addProperty("data", payload)
                    val operation = operation("201", original)

                    customize(operation, "wrapped")

                    val schema = schema(operation, "201")
                    containsSchema(schema, original) shouldBe true
                    schema.properties?.get("data") shouldBe null
                    schema.properties["code"]?.example shouldBe 201
                    original.properties["data"] shouldBeSameInstanceAs payload
                    original.properties["code"]?.example shouldBe 200
                    original.properties["message"]?.example shouldBe "생성되었습니다."
                }

                for (method in listOf("empty", "emptyEntity")) {
                    it("${method}의 데이터 없는 스키마에는 원본 메타데이터가 남는다") {
                        val source =
                            ObjectSchema()
                                .description("consumer description")
                                .deprecated(true)
                                .addProperty("message", StringSchema().example("saved"))
                                .addProperty("data", StringSchema())
                                .required(listOf("message", "data"))
                        source.addExtension("x-owner", "consumer")
                        val ref = Schema<Any>().`$ref`("#/components/schemas/Renamed")
                        for (base in listOf(ref, source)) {
                            val operation = operation("201", base)
                            val components = Components().addSchemas("Renamed", source)
                            val stem = if (base === ref) "RenamedWithoutData" else "CommonApiResponseWithoutData"
                            val occupied = StringSchema()
                            components.addSchemas(stem, occupied)
                            val doc = OpenAPI().components(components).path("/test", PathItem().get(operation))

                            customize(operation, method)
                            SwaggerConfig(SwaggerProperties()).emptyEnvelopeCustomizer().customise(doc)

                            val emptyRef = schema(operation, "201").allOf.single().`$ref`
                            val empty = components.schemas.getValue(emptyRef.removePrefix("#/components/schemas/"))
                            empty.description shouldBe source.description
                            empty.deprecated shouldBe source.deprecated
                            empty.extensions shouldBe source.extensions
                            empty.properties.getValue("message").example shouldBe "saved"
                            empty.required shouldBe listOf("message")
                            empty.properties shouldNotContainKey "data"
                            source.properties shouldContainKey "data"
                            source.required shouldContain "data"
                            components.schemas[stem] shouldBeSameInstanceAs occupied
                        }
                    }
                }
            }

            context("응답 문서에 별도 선언이 있으면") {
                it("두 번 문서화해도 응답을 한 번만 감싼다") {
                    for (original in listOf(Schema<Any>().type("object"), Schema<Any>().`$ref`("#/components/schemas/RenamedEnvelope"))) {
                        val operation = operation("200", original)
                        customize(operation)
                        val once = schema(operation, "200")

                        customize(operation)

                        schema(operation, "200") shouldBeSameInstanceAs once
                    }
                }

                it("본문이나 스키마가 없는 응답에 스키마를 추가하지 않는다") {
                    val operation = Operation().responses(ApiResponses().addApiResponse("204", ApiResponse().description("No Content")))
                    customize(operation)
                    operation.responses["204"]?.content shouldBe null

                    val noSchema =
                        Operation().responses(
                            ApiResponses().addApiResponse(
                                "200",
                                ApiResponse().content(Content().addMediaType("application/json", MediaType())),
                            ),
                        )
                    customize(noSchema)
                    noSchema.responses["200"]!!.content["application/json"]!!.schema shouldBe null

                    customize(Operation())
                }

                it("원본 오류 응답과 범위 또는 기본 응답을 유지한다") {
                    for (code in listOf("400", "2XX", "4XX", "5XX", "default")) {
                        val original = Schema<Any>().type("object")
                        val operation = operation(code, original)
                        customize(operation)
                        schema(operation, code) shouldBeSameInstanceAs original
                    }
                }

                it("명시한 속성을 해당 응답 코드와 미디어 타입에만 적용한다") {
                    val explicit = ObjectSchema().addProperty("data", StringSchema())
                    val inferred = StringSchema()
                    val xml = StringSchema()
                    val operation = operation("200", explicit)
                    operation.responses.addApiResponse("201", operation("201", inferred).responses["201"])
                    operation.responses["200"]!!.content.addMediaType("application/xml", MediaType().schema(xml))

                    customize(operation, "documented")

                    schema(operation, "200") shouldBeSameInstanceAs explicit
                    schema(operation, "201").properties["data"] shouldBeSameInstanceAs inferred
                    schema(operation, "200", "application/xml").properties["data"] shouldBeSameInstanceAs xml
                }
            }

            context("공통 응답 모델의 data 타입을 해석할 때") {
                it("null만 허용하는 필드는 속성과 필수 목록에서 제외한다") {
                    val nullSchemas =
                        listOf(
                            Schema<Any>().type("null"),
                            Schema<Any>().types(setOf("null")),
                            Schema<Any>().oneOf(listOf(Schema<Any>().type("null"))),
                            Schema<Any>().anyOf(listOf(Schema<Any>().oneOf(listOf(Schema<Any>().type("null"))))),
                        )
                    for (data in nullSchemas) {
                        val envelope = convertEnvelope(data)
                        envelope.properties shouldNotContainKey "data"
                        envelope.required.orEmpty() shouldNotContain "data"
                    }
                }

                it("null과 함께 허용된 다른 타입은 유지한다") {
                    val value = StringSchema().nullable(true)
                    val data = Schema<Any>().anyOf(listOf(value, Schema<Any>().type("null")))

                    val envelope = convertEnvelope(data)

                    envelope.properties["data"] shouldBeSameInstanceAs data
                    data.anyOf shouldBe listOf(value)
                    value.nullable shouldBe null
                    envelope.required.orEmpty() shouldNotContain "data"
                }

                it("Jackson 3 제네릭 타입에서도 상태 목록과 선택적 data를 유지한다") {
                    val type = mapper.typeFactory.constructParametricType(CommonApiResponse::class.java, String::class.java)
                    val data = StringSchema()

                    val envelope = convertEnvelope(data, type)

                    envelope.properties["data"] shouldBeSameInstanceAs data
                    envelope.required shouldNotContain "data"
                    envelope.properties.getValue("status").enum shouldBe HttpStatus.entries.map { it.toString() }
                }
            }
        }
    })

private fun convertEnvelope(
    data: Schema<*>,
    type: Type = CommonApiResponse::class.java,
): Schema<*> {
    val envelope = ObjectSchema().addProperty("status", StringSchema()).addProperty("data", data)
    envelope.required = listOf("status", "data")
    val converter = SwaggerConfig(SwaggerProperties()).commonApiResponseModelConverter()
    val delegate = ModelConverter { _, _, _ -> envelope }
    return ModelConverterContextImpl(listOf(converter, delegate)).resolve(AnnotatedType(type))
}

private fun operation(
    code: String,
    schema: Schema<*>,
): Operation =
    Operation().responses(
        ApiResponses().addApiResponse(
            code,
            ApiResponse().content(Content().addMediaType("application/json", MediaType().schema(schema))),
        ),
    )

private fun schema(
    operation: Operation,
    code: String,
    mediaType: String = "application/json",
): Schema<*> = operation.responses[code]!!.content[mediaType]!!.schema

private fun containsSchema(
    schema: Schema<*>,
    expected: Schema<*>,
): Boolean = schema === expected || schema.allOf.orEmpty().any { containsSchema(it, expected) }

private class SchemaTestController {
    fun plain(): String = "sample"

    @DocumentedResponse(
        responseCode = "200",
        content = [
            DocumentedContent(mediaType = "application/json", schemaProperties = [SchemaProperty(name = "data")]),
        ],
    )
    fun documented(): String = "sample"

    fun wrapped(): CommonApiResponse<String> = CommonApiResponse.success("OK", "sample")

    fun entity(): ResponseEntity<CommonApiResponse<String>> = ResponseEntity.ok(wrapped())

    fun empty(): CommonApiResponse<Nothing> = CommonApiResponse.success("OK")

    fun emptyEntity(): ResponseEntity<CommonApiResponse<Nothing>> = ResponseEntity.ok(empty())

    fun collection(): ResponseEntity<List<CommonApiResponse<Nothing>>> = ResponseEntity.ok(listOf(empty()))
}
