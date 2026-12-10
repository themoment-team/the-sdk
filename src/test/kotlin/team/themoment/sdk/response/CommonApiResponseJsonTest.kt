package team.themoment.sdk.response

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import org.springframework.http.HttpStatus
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.json.JsonMapper

class CommonApiResponseJsonTest :
    DescribeSpec({
        describe("공통 응답의 JSON 직렬화") {
            context("Jackson 3 기본 설정이면") {
                val mapper = JsonMapper.builder().build()
                for (status in listOf(HttpStatus.OK, HttpStatus.CREATED, HttpStatus.BAD_REQUEST)) {
                    it("${status.value()} 응답에 상태 문자열과 숫자 코드를 기록한다") {
                        val response = CommonApiResponse<Nothing>(status, status.value(), status.reasonPhrase)

                        val json = mapper.readTree(mapper.writeValueAsBytes(response))

                        json["status"].asString() shouldBe status.toString()
                        json["code"].asInt() shouldBe status.value()
                        json.has("data") shouldBe false
                    }
                }
            }

            context("애플리케이션이 enum 이름으로 직렬화하면") {
                it("status에 애플리케이션의 설정을 적용한다") {
                    val mapper = JsonMapper.builder().disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING).build()
                    val response = CommonApiResponse.error("에러", HttpStatus.BAD_REQUEST)

                    val json = mapper.readTree(mapper.writeValueAsBytes(response))

                    json["status"].asString() shouldBe "BAD_REQUEST"
                }
            }
        }
    })
