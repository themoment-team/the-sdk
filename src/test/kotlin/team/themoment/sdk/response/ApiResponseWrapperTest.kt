package team.themoment.sdk.response

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.springframework.core.MethodParameter
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import team.themoment.sdk.config.ResponseProperties

class ApiResponseWrapperTest :
    DescribeSpec({
        val wrapper = ApiResponseWrapper(ResponseProperties(notWrappingUrls = listOf("/internal/**")))
        val returnType = MethodParameter(Any::class.java.getMethod("toString"), -1)

        fun write(
            body: Any?,
            response: MockHttpServletResponse,
            path: String = "/v1/users",
        ): Any? =
            wrapper.beforeBodyWrite(
                body,
                returnType,
                MediaType.APPLICATION_JSON,
                JacksonJsonHttpMessageConverter::class.java,
                ServletServerHttpRequest(MockHttpServletRequest("GET", path)),
                ServletServerHttpResponse(response),
            )

        describe("컨트롤러 응답 래핑") {
            context("경로가 제외 패턴과 일치하면") {
                it("빈 본문이어도 컨트롤러가 지정한 200을 유지한다") {
                    val response = MockHttpServletResponse()

                    write(null, response, "/internal/users") shouldBe null
                    response.status shouldBe 200
                }
            }

            context("컨트롤러가 컬렉션과 201을 반환하면") {
                it("상태와 메시지를 201에 맞추고 컬렉션을 data에 담는다") {
                    val response = MockHttpServletResponse().apply { status = 201 }
                    val users = listOf("민수")

                    val body = write(users, response)

                    body shouldBe CommonApiResponse(HttpStatus.CREATED, 201, "Created", users)
                }
            }

            context("본문이 null이면") {
                for ((initial, expected) in listOf(200 to 204, 202 to 202)) {
                    it("HTTP 상태 ${initial}에 대해 본문 없이 ${expected}를 반환한다") {
                        val response = MockHttpServletResponse().apply { status = initial }

                        write(null, response) shouldBe null
                        response.status shouldBe expected
                    }
                }
            }

            context("본문을 허용하지 않는 상태에 컨트롤러가 데이터를 반환하면") {
                for (status in listOf(204, 205, 304)) {
                    it("${status}를 유지하고 본문을 비운다") {
                        val response = MockHttpServletResponse().apply { this.status = status }

                        write(listOf("민수"), response) shouldBe null
                        response.status shouldBe status
                    }
                }
            }

            context("컨트롤러가 비표준 HTTP 상태를 지정하면") {
                it("299를 유지하고 원본 본문을 그대로 전달한다") {
                    val response = MockHttpServletResponse().apply { status = 299 }
                    val users = listOf("민수")

                    write(users, response) shouldBeSameInstanceAs users
                    response.status shouldBe 299
                }
            }

            context("컨트롤러가 공통 응답을 직접 반환하면") {
                it("같은 객체를 전달하고 HTTP 상태를 객체의 상태와 맞춘다") {
                    val response = MockHttpServletResponse()
                    val body = CommonApiResponse.created("생성됨", "민수")

                    write(body, response) shouldBeSameInstanceAs body
                    response.status shouldBe 201
                }
            }

            context("Spring 오류 응답 맵에 404가 들어오면") {
                it("HTTP 상태를 404로 바꾸고 데이터 없는 공통 오류 응답을 만든다") {
                    val response = MockHttpServletResponse()

                    val body = write(mapOf("status" to 404, "path" to "/v1/users"), response)

                    response.status shouldBe 404
                    body shouldBe CommonApiResponse.error("Not Found", HttpStatus.NOT_FOUND)
                }
            }

            context("응답 맵의 status가 오류 범위 밖이거나 문자열이면") {
                for (mapStatus in listOf(399, 600, "404")) {
                    it("status 값 $mapStatus 때문에 HTTP 상태를 바꾸지 않고 맵을 data에 담는다") {
                        val response = MockHttpServletResponse().apply { status = 201 }
                        val payload = mapOf("status" to mapStatus)

                        val body = write(payload, response)

                        body shouldBe CommonApiResponse(HttpStatus.CREATED, 201, "Created", payload)
                        response.status shouldBe 201
                    }
                }
            }
        }
    })
