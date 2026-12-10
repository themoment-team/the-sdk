package team.themoment.sdk.logging

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import org.springframework.mock.web.MockHttpServletRequest

class CachedRequestBodyWrapperTest :
    DescribeSpec({
        fun form(
            method: String,
            body: String,
        ): MockHttpServletRequest =
            MockHttpServletRequest(method, "/token").apply {
                contentType = "application/x-www-form-urlencoded"
                setContent(body.toByteArray())
            }

        describe("캐시된 폼 요청의 파라미터 조회") {
            context("POST 쿼리와 본문에 같은 이름이 여러 번 나오면") {
                it("쿼리 값 뒤에 본문 값을 입력 순서대로 붙인다") {
                    val request = form("POST", "scope=write&scope=read").apply { addParameter("scope", "query") }

                    val wrapped = CachedRequestBodyWrapper(request)

                    wrapped.getParameter("scope") shouldBe "query"
                    wrapped.getParameterValues("scope")!!.toList() shouldBe listOf("query", "write", "read")
                }
            }

            context("잘못 인코딩된 항목 사이에 정상 값이 있으면") {
                it("잘못된 항목만 건너뛰고 정상 값과 빈 값을 복원한다") {
                    val request = form("POST", "bad=%ZZ&name=%ED%95%9C+%EA%B8%80&%ZZ=x&flag")

                    val wrapped = CachedRequestBodyWrapper(request)

                    wrapped.parameterNames.toList().toSet() shouldBe setOf("name", "flag")
                    wrapped.getParameter("name") shouldBe "한 글"
                    wrapped.getParameter("flag") shouldBe ""
                }
            }

            context("호출자가 반환된 파라미터 배열을 수정하면") {
                it("다음 조회에서 원래 값을 반환한다") {
                    val wrapped = CachedRequestBodyWrapper(form("POST", "scope=read"))

                    wrapped.getParameterValues("scope")!![0] = "first change"
                    wrapped.parameterMap.getValue("scope")[0] = "second change"

                    wrapped.getParameter("scope") shouldBe "read"
                }
            }

            context("PUT 폼 요청이면") {
                it("컨테이너 파라미터를 유지하고 다음 필터가 본문을 다시 읽을 수 있다") {
                    val request = form("PUT", "scope=write").apply { addParameter("scope", "query") }

                    val wrapped = CachedRequestBodyWrapper(request)

                    wrapped.getParameterValues("scope")!!.toList() shouldBe listOf("query")
                    wrapped.reader.readText() shouldBe "scope=write"
                    wrapped.reader.readText() shouldBe "scope=write"
                }
            }
        }
    })
