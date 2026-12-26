package com.newsrx.mcpplugin.tools

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import com.fasterxml.jackson.databind.node.ObjectNode
import com.newsrx.mcpplugin.mcp.{ToolAuthorizationException, ToolDef}
import gitbucket.core.model.{Account, CustomField, Issue, IssueAssignee, IssueComment, IssueCustomField, Label, Milestone, Priority}
import gitbucket.core.service.{AccountService, CustomFieldsService, IssuesService, LabelsService, MilestonesService, PrioritiesService, RepositoryService}
import gitbucket.core.service.IssuesService.IssueSearchCondition
import javax.servlet.http.HttpServletRequest
import java.time.LocalDate
import java.time.format.DateTimeParseException
import scala.jdk.CollectionConverters._

// ── Shared helpers ──────────────────────────────────────────────────────────

private[tools] trait IssueService
    extends IssuesService
    with RepositoryService
    with AccountService
    with CustomFieldsService
    with LabelsService
    with PrioritiesService
    with MilestonesService
    with SessionSupport
    with RepositoryAuthorization

private[tools] object IssueJson {
  def issueNode(
      mapper: ObjectMapper,
      issue: Issue,
      comments: Seq[IssueComment],
      labels: Seq[Label],
      assignees: Seq[IssueAssignee],
      milestone: Option[Milestone],
      priority: Option[Priority],
      customFields: Seq[(CustomField, Option[IssueCustomField])]
  ): ObjectNode = {
    val n = mapper.createObjectNode()
    n.put("number",     issue.issueId)
    n.put("owner",      issue.userName)
    n.put("repo",       issue.repositoryName)
    n.put("title",      issue.title)
    n.put("body",       issue.content.getOrElse(""))
    n.put("state",      if (issue.closed) "closed" else "open")
    n.put("closed",     issue.closed)
    n.put("author",     issue.openedUserName)
    n.put("is_pr",      issue.isPullRequest)
    n.put("created_at", issue.registeredDate.toString)
    n.put("updated_at", issue.updatedDate.toString)
    issue.milestoneId match {
      case Some(id) => n.put("milestone_id", id)
      case None     => n.putNull("milestone_id")
    }
    issue.priorityId match {
      case Some(id) => n.put("priority_id", id)
      case None     => n.putNull("priority_id")
    }

    val commentNodes = mapper.createArrayNode()
    comments.foreach { comment =>
      val commentNode = mapper.createObjectNode()
      commentNode.put("id",         comment.commentId)
      commentNode.put("action",     comment.action)
      commentNode.put("author",     comment.commentedUserName)
      commentNode.put("body",       comment.content)
      commentNode.put("created_at", comment.registeredDate.toString)
      commentNode.put("updated_at", comment.updatedDate.toString)
      commentNodes.add(commentNode)
    }
    n.put("comment_count", comments.size)
    n.set[com.fasterxml.jackson.databind.node.ArrayNode]("comments", commentNodes)

    val labelNodes = mapper.createArrayNode()
    labels.foreach { label =>
      val labelNode = mapper.createObjectNode()
      labelNode.put("id",         label.labelId)
      labelNode.put("name",       label.labelName)
      labelNode.put("color",      label.color)
      labelNode.put("font_color", label.fontColor)
      labelNodes.add(labelNode)
    }
    n.set[com.fasterxml.jackson.databind.node.ArrayNode]("labels", labelNodes)

    val assigneeNodes = mapper.createArrayNode()
    assignees.foreach(assignee => assigneeNodes.add(assignee.assigneeUserName))
    n.set[com.fasterxml.jackson.databind.node.ArrayNode]("assignees", assigneeNodes)

    val customFieldNodes = mapper.createObjectNode()
    customFields.foreach {
      case (field, Some(value)) => customFieldNodes.put(field.fieldName, value.value)
      case (field, None)        => customFieldNodes.putNull(field.fieldName)
    }
    n.set[ObjectNode]("custom_fields", customFieldNodes)

    milestone match {
      case Some(value) =>
        val milestoneNode = mapper.createObjectNode()
        milestoneNode.put("id",    value.milestoneId)
        milestoneNode.put("title", value.title)
        value.description match {
          case Some(description) => milestoneNode.put("description", description)
          case None              => milestoneNode.putNull("description")
        }
        value.dueDate match {
          case Some(date) => milestoneNode.put("due_date", date.toString)
          case None       => milestoneNode.putNull("due_date")
        }
        value.closedDate match {
          case Some(date) => milestoneNode.put("closed_at", date.toString)
          case None       => milestoneNode.putNull("closed_at")
        }
        n.set[ObjectNode]("milestone", milestoneNode)
      case None => n.putNull("milestone")
    }

    priority match {
      case Some(value) =>
        val priorityNode = mapper.createObjectNode()
        priorityNode.put("id",          value.priorityId)
        priorityNode.put("name",        value.priorityName)
        value.description match {
          case Some(description) => priorityNode.put("description", description)
          case None              => priorityNode.putNull("description")
        }
        priorityNode.put("is_default",  value.isDefault)
        priorityNode.put("ordering",    value.ordering)
        priorityNode.put("color",       value.color)
        priorityNode.put("font_color",  value.fontColor)
        n.set[ObjectNode]("priority", priorityNode)
      case None => n.putNull("priority")
    }
    n
  }
}

private[tools] object IssueCustomFieldValues {
  def requested(args: JsonNode): Seq[(String, String)] = {
    val customFields = Option(args.get("custom_fields"))
      .filter(_.isObject)
      .getOrElse(throw new IllegalArgumentException("custom_fields must be an object"))
    val fields = customFields.fieldNames().asScala.toSeq.map { name =>
      val value = customFields.get(name)
      if (name.isEmpty) {
        throw new IllegalArgumentException("custom field names must not be empty")
      }
      if (value == null || !value.isTextual) {
        throw new IllegalArgumentException(s"value for custom field '$name' must be a string")
      }
      name -> value.asText()
    }
    if (fields.isEmpty) {
      throw new IllegalArgumentException("custom_fields must contain at least one field")
    }
    fields
  }

  def validate(field: CustomField, value: String): Option[String] = {
    if (value.length > 200) {
      Some(s"custom field '${field.fieldName}' must not exceed 200 characters")
    } else if (value.isEmpty) {
      None
    } else {
      field.fieldType match {
        case "long" =>
          if (value.toLongOption.isDefined) None else Some(s"custom field '${field.fieldName}' must be an integer")
        case "double" =>
          if (value.toDoubleOption.isDefined) None else Some(s"custom field '${field.fieldName}' must be a number")
        case "string" => None
        case "date" =>
          try {
            LocalDate.parse(value)
            None
          } catch {
            case _: DateTimeParseException =>
              Some(s"custom field '${field.fieldName}' must use the YYYY-MM-DD date format")
          }
        case "enum" =>
          val options = field.constraints.toSeq.flatMap(_.split(",", -1).map(_.trim)).filter(_.nonEmpty)
          if (options.contains(value)) None
          else Some(s"custom field '${field.fieldName}' must be one of: ${options.mkString(", ")}")
        case fieldType =>
          Some(s"custom field '${field.fieldName}' has unsupported type '$fieldType'")
      }
    }

  }
}

private[tools] object IssueTarget {
  def requireRegularIssue(owner: String, repo: String, number: Int, issue: Issue): Issue =
    if (issue.isPullRequest) {
      throw new IllegalArgumentException(s"issue #$number in $owner/$repo is a pull request")
    } else {
      issue
    }
}

// ── list_issues ─────────────────────────────────────────────────────────────

class ListIssuesTool extends ToolDef with IssueService {
  val name        = "list_issues"
  val description = "List issues with comments, custom fields, and related metadata (excludes pull requests)"

  def inputSchema(mapper: ObjectMapper) = objectSchema(
    mapper,
    required = Seq("owner", "repo"),
    "owner" -> strNode(mapper, "Repository owner"),
    "repo"  -> strNode(mapper, "Repository name"),
    "state" -> strEnum(mapper, "Filter by state (default: open)", "open", "closed", "all"),
    "limit" -> boundedIntNode(mapper, "Maximum results (default: 30, minimum: 1, maximum: 100)", 1, 100)
  )

  def execute(args: JsonNode, account: Account, request: HttpServletRequest, mapper: ObjectMapper): JsonNode = {
    val owner = str(args, "owner")
    val repo  = str(args, "repo")
    val state = strOpt(args, "state").getOrElse("open")
    val limit = intOpt(args, "limit", 30)
    require(Set("open", "closed", "all").contains(state), s"invalid issue state: $state")
    require(limit >= 1 && limit <= 100, "limit must be between 1 and 100")
    val effectiveLimit = limit

    implicit val session = blockingSession(request)
    requireRepositoryRead(owner, repo, account)

    val condition = new IssueSearchCondition(
      labels = Set.empty, milestone = None, priority = None,
      author = None, assigned = None, mentioned = None,
      state = state, sort = "created", direction = "desc",
      visibility = None, groups = Set.empty, others = Nil
    )

    val all = searchIssueByApi(condition, 0, effectiveLimit, (owner, repo))
    val arr = mapper.createArrayNode()
    all.foreach { t =>
      if (!t._1.isPullRequest) {
        val issue = t._1
        arr.add(IssueJson.issueNode(
          mapper,
          issue,
          getComments(owner, repo, issue.issueId),
          getIssueLabels(owner, repo, issue.issueId),
          getIssueAssignees(owner, repo, issue.issueId),
          issue.milestoneId.flatMap(id => getMilestone(owner, repo, id)),
          issue.priorityId.flatMap(id => getPriority(owner, repo, id)),
          getCustomFieldsWithValue(owner, repo, issue.issueId)
        ))
      }
    }

    val root = mapper.createObjectNode()
    root.put("count", arr.size)
    root.set[ObjectNode]("issues", arr)
    jsonContent(mapper, root)
  }
}

// ── get_issue ───────────────────────────────────────────────────────────────

class GetIssueTool extends ToolDef with IssueService {
  val name        = "get_issue"
  val description = "Get all issue fields, including custom fields, comments, and related metadata"

  def inputSchema(mapper: ObjectMapper) = objectSchema(
    mapper,
    required = Seq("owner", "repo", "number"),
    "owner"  -> strNode(mapper, "Repository owner"),
    "repo"   -> strNode(mapper, "Repository name"),
    "number" -> positiveIntNode(mapper, "Issue number")
  )

  def execute(args: JsonNode, account: Account, request: HttpServletRequest, mapper: ObjectMapper): JsonNode = {
    val owner  = str(args, "owner")
    val repo   = str(args, "repo")
    val number = positiveInt(args, "number")

    implicit val session = blockingSession(request)
    requireRepositoryRead(owner, repo, account)

    getIssue(owner, repo, number.toString) match {
      case None =>
        throw new NoSuchElementException(s"issue #$number not found in $owner/$repo")
      case Some(issue) =>
        IssueTarget.requireRegularIssue(owner, repo, number, issue)
        val node = IssueJson.issueNode(
          mapper,
          issue,
          getComments(owner, repo, issue.issueId),
          getIssueLabels(owner, repo, issue.issueId),
          getIssueAssignees(owner, repo, issue.issueId),
          issue.milestoneId.flatMap(id => getMilestone(owner, repo, id)),
          issue.priorityId.flatMap(id => getPriority(owner, repo, id)),
          getCustomFieldsWithValue(owner, repo, issue.issueId)
        )
        jsonContent(mapper, node)
    }
  }
}

// ── update_issue_custom_fields ──────────────────────────────────────────────

class UpdateIssueCustomFieldsTool extends ToolDef with IssueService {
  val name        = "update_issue_custom_fields"
  val description = "Update one or more custom field values on a GitBucket issue"

  def inputSchema(mapper: ObjectMapper) = {
    val customFieldsNode = mapper.createObjectNode()
    customFieldsNode.put("type", "object")
    customFieldsNode.put("description", "Custom field names and string values to update")
    val valueSchema = strNode(mapper, "Value for this custom field; use an empty string to clear it")
    customFieldsNode.set[ObjectNode]("additionalProperties", valueSchema)

    objectSchema(
      mapper,
      required = Seq("owner", "repo", "issue_number", "custom_fields"),
      "owner"         -> strNode(mapper, "Repository owner"),
      "repo"          -> strNode(mapper, "Repository name"),
      "issue_number"  -> positiveIntNode(mapper, "Issue number"),
      "custom_fields" -> customFieldsNode
    )
  }

  def execute(args: JsonNode, account: Account, request: HttpServletRequest, mapper: ObjectMapper): JsonNode = {
    if (account == null) {
      throw new ToolAuthorizationException("authentication required")
    }

    val owner       = str(args, "owner")
    val repo        = str(args, "repo")
    val issueNumber = positiveInt(args, "issue_number")
    val requested   = IssueCustomFieldValues.requested(args)

    implicit val session = blockingSession(request)
    requireRepositoryWrite(owner, repo, account)

    val issue = getIssue(owner, repo, issueNumber.toString).getOrElse(
      throw new NoSuchElementException(s"issue #$issueNumber not found in $owner/$repo")
    )
    IssueTarget.requireRegularIssue(owner, repo, issueNumber, issue)

    val availableFields = getCustomFields(owner, repo)
    val updates = requested.map { case (fieldName, value) =>
      val field = availableFields.find(_.fieldName == fieldName).getOrElse(
        throw new IllegalArgumentException(s"custom field '$fieldName' not found in $owner/$repo")
      )
      if (!field.enableForIssues) {
        throw new IllegalArgumentException(s"custom field '$fieldName' is not enabled for issues")
      }
      IssueCustomFieldValues.validate(field, value).foreach { error =>
        throw new IllegalArgumentException(error)
      }
      field -> value
    }

    try {
      updates.foreach { case (field, value) =>
        insertOrUpdateCustomFieldValue(field, owner, repo, issueNumber, value)
      }

      val result = mapper.createObjectNode()
      result.put("issue_number", issueNumber)
      val customFields = mapper.createObjectNode()
      getCustomFieldsWithValue(owner, repo, issueNumber).foreach {
        case (field, Some(value)) => customFields.put(field.fieldName, value.value)
        case (field, None)        => customFields.putNull(field.fieldName)
      }
      result.set[ObjectNode]("custom_fields", customFields)
      jsonContent(mapper, result)
    } catch {
      case e: Exception =>
        session.conn.rollback()
        throw e
    }
  }
}

// ── create_issue ─────────────────────────────────────────────────────────────

class CreateIssueTool extends ToolDef with IssueService {
  val name        = "create_issue"
  val description = "Create a new issue in a GitBucket repository"

  def inputSchema(mapper: ObjectMapper) = objectSchema(
    mapper,
    required = Seq("owner", "repo", "title"),
    "owner" -> strNode(mapper, "Repository owner"),
    "repo"  -> strNode(mapper, "Repository name"),
    "title" -> strNode(mapper, "Issue title"),
    "body"  -> strNode(mapper, "Issue body (Markdown supported)")
  )

  def execute(args: JsonNode, account: Account, request: HttpServletRequest, mapper: ObjectMapper): JsonNode = {
    val owner = str(args, "owner")
    val repo  = str(args, "repo")
    val title = str(args, "title")
    val body  = strOpt(args, "body")

    implicit val session = blockingSession(request)
    requireRepositoryWrite(owner, repo, account)

    val issueId = insertIssue(owner, repo,
      loginUser     = account.userName,
      title         = title,
      milestoneId   = None,
      priorityId    = None,
      content       = body,
      isPullRequest = false
    )

    val result = mapper.createObjectNode()
    result.put("number", issueId)
    result.put("title",  title)
    result.put("state",  "open")
    result.put("author", account.userName)
    jsonContent(mapper, result)
  }
}

// ── close_issue ──────────────────────────────────────────────────────────────

class CloseIssueTool extends ToolDef with IssueService {
  val name        = "close_issue"
  val description = "Close an issue"

  def inputSchema(mapper: ObjectMapper) = objectSchema(
    mapper,
    required = Seq("owner", "repo", "number"),
    "owner"  -> strNode(mapper, "Repository owner"),
    "repo"   -> strNode(mapper, "Repository name"),
    "number" -> positiveIntNode(mapper, "Issue number"),
    "reason" -> strNode(mapper, "Optional closing comment")
  )

  def execute(args: JsonNode, account: Account, request: HttpServletRequest, mapper: ObjectMapper): JsonNode = {
    val owner  = str(args, "owner")
    val repo   = str(args, "repo")
    val number = positiveInt(args, "number")
    val reason = strOpt(args, "reason")

    implicit val session = blockingSession(request)
    requireRepositoryWrite(owner, repo, account)

    val issue = getIssue(owner, repo, number.toString).getOrElse(
      throw new NoSuchElementException(s"issue #$number not found in $owner/$repo")
    )
    IssueTarget.requireRegularIssue(owner, repo, number, issue)

    reason.foreach(r => createComment(owner, repo, account.userName, number, r, "close"))
    updateClosed(owner, repo, number, closed = true)

    textContent(mapper, s"Issue #$number in $owner/$repo closed")
  }
}

// ── reopen_issue ─────────────────────────────────────────────────────────────

class ReopenIssueTool extends ToolDef with IssueService {
  val name        = "reopen_issue"
  val description = "Reopen a closed issue"

  def inputSchema(mapper: ObjectMapper) = objectSchema(
    mapper,
    required = Seq("owner", "repo", "number"),
    "owner"  -> strNode(mapper, "Repository owner"),
    "repo"   -> strNode(mapper, "Repository name"),
    "number" -> positiveIntNode(mapper, "Issue number")
  )

  def execute(args: JsonNode, account: Account, request: HttpServletRequest, mapper: ObjectMapper): JsonNode = {
    val owner  = str(args, "owner")
    val repo   = str(args, "repo")
    val number = positiveInt(args, "number")

    implicit val session = blockingSession(request)
    requireRepositoryWrite(owner, repo, account)

    val issue = getIssue(owner, repo, number.toString).getOrElse(
      throw new NoSuchElementException(s"issue #$number not found in $owner/$repo")
    )
    IssueTarget.requireRegularIssue(owner, repo, number, issue)

    createComment(owner, repo, account.userName, number, "", "reopen")
    updateClosed(owner, repo, number, closed = false)

    textContent(mapper, s"Issue #$number in $owner/$repo reopened")
  }
}

// ── add_issue_comment ────────────────────────────────────────────────────────

class AddIssueCommentTool extends ToolDef with IssueService {
  val name        = "add_issue_comment"
  val description = "Add a comment to an issue"

  def inputSchema(mapper: ObjectMapper) = objectSchema(
    mapper,
    required = Seq("owner", "repo", "number", "body"),
    "owner"  -> strNode(mapper, "Repository owner"),
    "repo"   -> strNode(mapper, "Repository name"),
    "number" -> positiveIntNode(mapper, "Issue number"),
    "body"   -> strNode(mapper, "Comment text (Markdown supported)")
  )

  def execute(args: JsonNode, account: Account, request: HttpServletRequest, mapper: ObjectMapper): JsonNode = {
    val owner  = str(args, "owner")
    val repo   = str(args, "repo")
    val number = positiveInt(args, "number")
    val body   = str(args, "body")

    implicit val session = blockingSession(request)
    requireRepositoryWrite(owner, repo, account)

    val issue = getIssue(owner, repo, number.toString).getOrElse(
      throw new NoSuchElementException(s"issue #$number not found in $owner/$repo")
    )
    IssueTarget.requireRegularIssue(owner, repo, number, issue)

    val commentId = createComment(owner, repo, account.userName, number, body, "comment")

    val result = mapper.createObjectNode()
    result.put("comment_id",    commentId)
    result.put("issue_number",  number)
    result.put("author",        account.userName)
    result.put("body",          body)
    jsonContent(mapper, result)
  }
}
