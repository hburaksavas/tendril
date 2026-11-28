package dev.tendril.endpoints

import dev.tendril.SpringTestCase
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner

class SwaggerLinksTest : SpringTestCase() {

    private fun springdoc() {
        myFixture.addClass("package org.springdoc.core.properties; public class SwaggerUiConfigProperties {}")
        myFixture.addClass(
            "package io.swagger.v3.oas.annotations; public @interface Operation { String operationId() default \"\"; String[] tags() default {}; }",
        )
        myFixture.addClass("package io.swagger.v3.oas.annotations.tags; public @interface Tag { String name(); }")
    }

    private fun endpoint(method: String) = EndpointScanner.scan(project).single { it.methodName == method }

    fun `test kebab case like springdoc`() {
        assertEquals("order-controller", SwaggerLinks.kebab("OrderController"))
        assertEquals("v-2-api", SwaggerLinks.kebab("V2Api"))
        assertEquals("http-status-controller", SwaggerLinks.kebab("HTTPStatusController"))
    }

    fun `test no swagger library gives no link`() {
        myFixture.addClass("package app; @org.springframework.web.bind.annotation.RestController public class OrderController { @org.springframework.web.bind.annotation.GetMapping(\"/orders\") public void list() {} }")
        assertNull(SwaggerLinks.url(project, endpoint("list")))
    }

    fun `test default tag and operation id`() {
        springdoc()
        myFixture.addFileToProject("application.properties", "server.port=9000\nserver.servlet.context-path=/shop\n")
        myFixture.addClass("package app; @org.springframework.web.bind.annotation.RestController public class OrderController { @org.springframework.web.bind.annotation.GetMapping(\"/orders\") public void list() {} }")
        assertEquals("http://localhost:9000/shop/swagger-ui.html#/order-controller/list", SwaggerLinks.url(project, endpoint("list")))
    }

    fun `test tag and operation annotations and custom path`() {
        springdoc()
        myFixture.addFileToProject("application.properties", "springdoc.swagger-ui.path=/docs\n")
        myFixture.addClass(
            """
            package app;
            import io.swagger.v3.oas.annotations.Operation;
            @io.swagger.v3.oas.annotations.tags.Tag(name = "Order API")
            @org.springframework.web.bind.annotation.RestController
            public class OrderController {
                @org.springframework.web.bind.annotation.GetMapping("/orders") public void list() {}
                @Operation(operationId = "createOrder") @org.springframework.web.bind.annotation.PostMapping("/orders") public void create() {}
            }
            """.trimIndent(),
        )
        assertEquals("http://localhost:8080/docs#/Order%20API/list", SwaggerLinks.url(project, endpoint("list")))
        assertEquals("http://localhost:8080/docs#/Order%20API/createOrder", SwaggerLinks.url(project, endpoint("create")))
    }

    fun `test shared method name links only the tag`() {
        springdoc()
        myFixture.addClass("package app; @org.springframework.web.bind.annotation.RestController public class A { @org.springframework.web.bind.annotation.GetMapping(\"/a\") public void list() {} }")
        myFixture.addClass("package app; @org.springframework.web.bind.annotation.RestController public class B { @org.springframework.web.bind.annotation.GetMapping(\"/b\") public void list() {} }")
        val a = EndpointScanner.scan(project).single { it.path == "/a" }
        assertEquals("http://localhost:8080/swagger-ui.html#/a", SwaggerLinks.url(project, a))
    }

    fun `test deep linking turned off opens the page`() {
        springdoc()
        myFixture.addFileToProject("application.properties", "springdoc.swagger-ui.deep-linking=false\n")
        myFixture.addClass("package app; @org.springframework.web.bind.annotation.RestController public class OrderController { @org.springframework.web.bind.annotation.GetMapping(\"/orders\") public void list() {} }")
        assertEquals("http://localhost:8080/swagger-ui.html", SwaggerLinks.url(project, endpoint("list")))
    }

    fun `test feign call opens the called service on the operation`() {
        springdoc()
        myFixture.addClass("package app; @org.springframework.web.bind.annotation.RestController @org.springframework.web.bind.annotation.RequestMapping(\"/api\") public class OrderController { @org.springframework.web.bind.annotation.GetMapping(\"/orders/{id}\") public void get(long id) {} }")
        myFixture.addClass(
            "package app; @org.springframework.cloud.openfeign.FeignClient(name = \"orders\", url = \"http://orders:8081\", path = \"/api\") " +
                "public interface Orders { @org.springframework.web.bind.annotation.GetMapping(\"/orders/{id}\") void get(long id); " +
                "@org.springframework.web.bind.annotation.GetMapping(\"/stock\") void stock(); }",
        )
        val info = FeignResolver.resolve(project, FeignScanner.scan(project).single(), null)
        val get = info.def.calls.single { it.methodName == "get" }
        val stock = info.def.calls.single { it.methodName == "stock" }
        assertEquals("http://orders:8081/swagger-ui.html#/order-controller/get", SwaggerLinks.url(project, info, get))
        assertEquals("http://orders:8081/swagger-ui.html", SwaggerLinks.url(project, info, stock))
        assertEquals("http://orders:8081/swagger-ui.html", SwaggerLinks.url(project, info, null))
    }

    fun `test feign client without address has no link`() {
        myFixture.addClass("package app; @org.springframework.cloud.openfeign.FeignClient(name = \"billing\") public interface Billing {}")
        val info = FeignResolver.resolve(project, FeignScanner.scan(project).single(), null)
        assertNull(SwaggerLinks.url(project, info, null))
    }
}
