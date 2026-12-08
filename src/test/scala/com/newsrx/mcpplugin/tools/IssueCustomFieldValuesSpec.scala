package com.newsrx.mcpplugin.tools

import com.fasterxml.jackson.databind.ObjectMapper
import gitbucket.core.model.CustomField
import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

@RunWith(classOf[JUnitRunner])
class IssueCustomFieldValuesSpec extends AnyFunSuite with Matchers {
  private val mapper = new ObjectMapper()

  private def field(fieldType: String, constraints: Option[String] = None): CustomField =
    CustomField(
      "alice", "project", 1, "workflow_status", fieldType, constraints,
      enableForIssues = true, enableForPullRequests = false
    )

  test("requested accepts arbitrary custom field names with string values") {
    val args = mapper.readTree("""{"custom_fields":{"Agent / Type":"implementer","status":"in_progress"}}""")

    IssueCustomFieldValues.requested(args) shouldBe Seq(
      "Agent / Type" -> "implementer",
      "status" -> "in_progress"
    )
  }

  test("requested rejects a missing, empty, or non-object custom_fields value") {
    Seq("{}", """{"custom_fields":[]}""", """{"custom_fields":{}}""").foreach { json =>
      an[IllegalArgumentException] should be thrownBy IssueCustomFieldValues.requested(mapper.readTree(json))
    }
  }

  test("requested requires every custom field value to be a string") {
    val args = mapper.readTree("""{"custom_fields":{"status":null}}""")

    an[IllegalArgumentException] should be thrownBy IssueCustomFieldValues.requested(args)
  }

  test("validate accepts values supported by each GitBucket custom field type") {
    IssueCustomFieldValues.validate(field("long"), "42") shouldBe None
    IssueCustomFieldValues.validate(field("double"), "3.14") shouldBe None
    IssueCustomFieldValues.validate(field("string"), "any text") shouldBe None
    IssueCustomFieldValues.validate(field("date"), "2026-12-08") shouldBe None
    IssueCustomFieldValues.validate(field("enum", Some("open, in_progress, closed")), "in_progress") shouldBe None
    IssueCustomFieldValues.validate(field("enum", Some("open, in_progress, closed")), "") shouldBe None
  }

  test("validate rejects invalid typed values and enum values") {
    IssueCustomFieldValues.validate(field("long"), "not-a-number") shouldBe defined
    IssueCustomFieldValues.validate(field("double"), "not-a-number") shouldBe defined
    IssueCustomFieldValues.validate(field("date"), "2026-02-30") shouldBe defined
    IssueCustomFieldValues.validate(field("enum", Some("open, closed")), "pending") shouldBe defined
    IssueCustomFieldValues.validate(field("unknown"), "value") shouldBe defined
  }
}
