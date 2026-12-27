package com.newsrx.mcpplugin

import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

@RunWith(classOf[JUnitRunner])
class MCPControllerSpec extends AnyFunSuite with Matchers {
  test("Basic authentication scheme matching is case-insensitive") {
    Seq("Basic ", "basic ", "BASIC ", "bAsIc ").foreach { prefix =>
      MCPController.hasBasicAuthScheme(s"${prefix}dXNlcjpwYXNz") shouldBe true
    }
  }

  test("Basic authentication scheme matching rejects other or malformed schemes") {
    Seq("Bearer dXNlcjpwYXNz", "Basic", "BasicX dXNlcjpwYXNz").foreach { header =>
      MCPController.hasBasicAuthScheme(header) shouldBe false
    }
  }
}
