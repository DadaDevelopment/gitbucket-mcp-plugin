package com.newsrx.mcpplugin.tools

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.JsonNode
import com.newsrx.mcpplugin.mcp.ToolAuthorizationException
import gitbucket.core.model.{Account, CustomField, Issue, IssueCustomField, Repository, RepositoryOptions}
import gitbucket.core.service.RepositoryService.RepositoryInfo
import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import java.util.Date
import javax.servlet.http.HttpServletRequest

@RunWith(classOf[JUnitRunner])
class IssueCustomFieldValuesSpec extends AnyFunSuite with Matchers {
  private val mapper = new ObjectMapper()

  private type DbSession = gitbucket.core.model.Profile.profile.blockingApi.Session

  private def field(fieldType: String, constraints: Option[String] = None): CustomField =
    CustomField(
      "alice", "project", 1, "workflow_status", fieldType, constraints,
      enableForIssues = true, enableForPullRequests = false
    )

  private def issueField(id: Int, name: String): CustomField =
    CustomField(
      "alice", "project", id, name, "string", None,
      enableForIssues = true, enableForPullRequests = false
    )

  private def account(userName: String): Account =
    Account(
      userName, userName, s"$userName@example.com", "", false, None,
      new Date(0L), new Date(0L), None, None, false, false, None
    )

  private class FakeUpdateIssueCustomFieldsTool(
    fields: List[CustomField],
    initialValues: Map[String, String],
    authorizedUsers: Set[String] = Set("alice"),
    privateRepository: Boolean = true
  ) extends UpdateIssueCustomFieldsTool {
    val writes = scala.collection.mutable.ArrayBuffer.empty[(String, String)]
    val repositoryLookups = scala.collection.mutable.ArrayBuffer.empty[(String, String)]
    var issueLookups = 0
    private val values = scala.collection.mutable.Map.from(initialValues)
    private val repository = Repository(
      "alice", "project", privateRepository, None, "main",
      new Date(0L), new Date(0L), new Date(0L),
      None, None, None, None,
      RepositoryOptions("default", None, "default", None, true, "merge", "merge", false)
    )
    private val issue = Issue(
      "alice", "project", 12, "alice", None, None,
      "A task", None, closed = false, new Date(0L), new Date(0L), isPullRequest = false
    )

    override protected def blockingSession(
      implicit request: HttpServletRequest
    ): slick.jdbc.JdbcBackend.Session = null

    override def getRepository(owner: String, repositoryName: String)(
      implicit session: DbSession
    ): Option[RepositoryInfo] = {
      repositoryLookups += owner -> repositoryName
      Some(RepositoryInfo(owner, repositoryName, repository, 0, 0, 0, 0, Seq.empty, Seq.empty, Seq.empty))
    }

    override def isWritable(repository: Repository, loginAccount: Option[Account])(
      implicit session: DbSession
    ): Boolean = loginAccount.exists(user => authorizedUsers.contains(user.userName))

    override def getIssue(owner: String, repository: String, issueId: String)(
      implicit session: DbSession
    ): Option[Issue] = {
      issueLookups += 1
      Some(issue)
    }

    override def getCustomFields(owner: String, repository: String)(
      implicit session: DbSession
    ): List[CustomField] = fields

    override def insertOrUpdateCustomFieldValue(
      field: CustomField,
      userName: String,
      repositoryName: String,
      issueId: Int,
      value: String
    )(implicit session: DbSession): Unit = {
      writes += field.fieldName -> value
      values.update(field.fieldName, value)
    }

    override def getCustomFieldsWithValue(owner: String, repository: String, issueId: Int)(
      implicit session: DbSession
    ): List[(CustomField, Option[IssueCustomField])] =
      fields.map { field =>
        field -> values.get(field.fieldName).map { value =>
          IssueCustomField("alice", "project", issueId, field.fieldId, value)
        }
      }

    def storedValues: Map[String, String] = values.toMap
  }

  private def execute(tool: UpdateIssueCustomFieldsTool, args: String): JsonNode =
    execute(tool, args, account("alice"))

  private def execute(
    tool: UpdateIssueCustomFieldsTool,
    args: String,
    user: Account
  ): JsonNode = {
    val response = tool.execute(mapper.readTree(args), user, null, mapper)
    mapper.readTree(response.get("content").get(0).get("text").asText())
  }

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

  test("repository owner with write permission updates multiple custom fields") {
    val fields = List(issueField(1, "workflow_status"), issueField(2, "Agent / Type"))
    val tool = new FakeUpdateIssueCustomFieldsTool(fields, Map.empty)

    val result = execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"in_progress","Agent / Type":"assistant"}}"""
    )

    tool.writes.toSeq shouldBe Seq(
      "workflow_status" -> "in_progress",
      "Agent / Type" -> "assistant"
    )
    result.get("issue_number").asInt() shouldBe 12
    result.get("custom_fields").get("workflow_status").asText() shouldBe "in_progress"
    result.get("custom_fields").get("Agent / Type").asText() shouldBe "assistant"
  }

  test("authorized collaborator can update custom fields") {
    val fields = List(issueField(1, "workflow_status"))
    val tool = new FakeUpdateIssueCustomFieldsTool(fields, Map.empty, Set("alice", "developer"))

    val result = execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"in_progress"}}""",
      account("developer")
    )

    tool.writes.toSeq shouldBe Seq("workflow_status" -> "in_progress")
    result.get("custom_fields").get("workflow_status").asText() shouldBe "in_progress"
  }

  test("read-only user is denied before issue lookup or custom field writes") {
    val fields = List(issueField(1, "workflow_status"))
    val tool = new FakeUpdateIssueCustomFieldsTool(fields, Map("workflow_status" -> "open"))

    an[ToolAuthorizationException] should be thrownBy execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"closed"}}""",
      account("guest")
    )

    tool.issueLookups shouldBe 0
    tool.writes shouldBe empty
    tool.storedValues shouldBe Map("workflow_status" -> "open")
  }

  test("unauthorized user cannot access a private repository's issue") {
    val fields = List(issueField(1, "workflow_status"))
    val tool = new FakeUpdateIssueCustomFieldsTool(fields, Map("workflow_status" -> "open"))

    an[ToolAuthorizationException] should be thrownBy execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"closed"}}""",
      account("outsider")
    )

    tool.repositoryLookups shouldBe Seq("alice" -> "project")
    tool.issueLookups shouldBe 0
    tool.writes shouldBe empty
    tool.storedValues shouldBe Map("workflow_status" -> "open")
  }

  test("unauthenticated request is rejected before repository or issue lookup") {
    val fields = List(issueField(1, "workflow_status"))
    val tool = new FakeUpdateIssueCustomFieldsTool(fields, Map("workflow_status" -> "open"))

    an[ToolAuthorizationException] should be thrownBy execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"closed"}}""",
      null
    )

    tool.repositoryLookups shouldBe empty
    tool.issueLookups shouldBe 0
    tool.writes shouldBe empty
    tool.storedValues shouldBe Map("workflow_status" -> "open")
  }

  test("unauthorized multi-field update changes none of the existing values") {
    val fields = List(issueField(1, "workflow_status"), issueField(2, "Agent / Type"))
    val initial = Map("workflow_status" -> "open", "Agent / Type" -> "reviewer")
    val tool = new FakeUpdateIssueCustomFieldsTool(fields, initial)

    an[ToolAuthorizationException] should be thrownBy execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"closed","Agent / Type":"assistant"}}""",
      account("outsider")
    )

    tool.issueLookups shouldBe 0
    tool.writes shouldBe empty
    tool.storedValues shouldBe initial
  }

  test("execute preserves custom field values that were not requested") {
    val fields = List(issueField(1, "workflow_status"), issueField(2, "Agent / Type"))
    val tool = new FakeUpdateIssueCustomFieldsTool(
      fields,
      Map("workflow_status" -> "open", "Agent / Type" -> "reviewer")
    )

    val result = execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"closed"}}"""
    )

    tool.storedValues shouldBe Map("workflow_status" -> "closed", "Agent / Type" -> "reviewer")
    result.get("custom_fields").get("workflow_status").asText() shouldBe "closed"
    result.get("custom_fields").get("Agent / Type").asText() shouldBe "reviewer"
    tool.writes.toSeq shouldBe Seq("workflow_status" -> "closed")
  }

  test("execute rejects an invalid custom field before writing any requested values") {
    val fields = List(issueField(1, "workflow_status"))
    val tool = new FakeUpdateIssueCustomFieldsTool(fields, Map("workflow_status" -> "open"))

    an[IllegalArgumentException] should be thrownBy execute(
      tool,
      """{"owner":"alice","repo":"project","issue_number":12,"custom_fields":{"workflow_status":"closed","missing_field":"value"}}"""
    )

    tool.writes shouldBe empty
    tool.storedValues shouldBe Map("workflow_status" -> "open")
  }
}
