package com.newsrx.mcpplugin

import com.fasterxml.jackson.databind.node.ObjectNode
import com.newsrx.mcpplugin.mcp.{JsonRpc, MCPProtocol, MCPSessionManager, ToolAuthorizationException, ToolRegistry}
import com.newsrx.mcpplugin.tools.SessionSupport
import gitbucket.core.controller.ControllerBase
import gitbucket.core.model.Account
import gitbucket.core.service.{AccountService, RepositoryService, SystemSettingsService}
import gitbucket.core.servlet.Database
import java.util.Base64
import javax.servlet.http.HttpServletResponse

class MCPController
    extends ControllerBase
    with AccountService
    with RepositoryService
    with SystemSettingsService
    with SessionSupport {

  // ── Routes ────────────────────────────────────────────────────────────────

  post("/plugin-mcp/") {
    contentType = "application/json; charset=UTF-8"
    withAuth { account =>
      handleJsonRpc(account)
    }
  }

  // Some MCP clients POST without trailing slash
  post("/plugin-mcp") {
    contentType = "application/json; charset=UTF-8"
    withAuth { account =>
      handleJsonRpc(account)
    }
  }

  delete("/plugin-mcp/") {
    contentType = "application/json; charset=UTF-8"
    withAuth { account =>
      terminateSession(account)
    }
  }

  delete("/plugin-mcp") {
    contentType = "application/json; charset=UTF-8"
    withAuth { account =>
      terminateSession(account)
    }
  }

  get("/plugin-mcp/") {
    response.setHeader("Allow", "POST, DELETE")
    response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED)
    contentType = "application/json; charset=UTF-8"
    JsonRpc.errorResponse(mapper, None, JsonRpc.McpError, "SSE streams are not provided on the Streamable HTTP endpoint")
  }

  get("/plugin-mcp") {
    response.setHeader("Allow", "POST, DELETE")
    response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED)
    contentType = "application/json; charset=UTF-8"
    JsonRpc.errorResponse(mapper, None, JsonRpc.McpError, "SSE streams are not provided on the Streamable HTTP endpoint")
  }

  get("/plugin-mcp/sse") {
    withAuth { account =>
      contentType = "text/event-stream; charset=UTF-8"
      response.setHeader("Cache-Control", "no-cache")
      response.setHeader("X-Accel-Buffering", "no")
      // Send an endpoint event as required by the MCP SSE transport spec so
      // that clients know where to POST their requests.
      val endpointUrl = s"${baseUrl(request)}/plugin-mcp/"
      s"event: endpoint\ndata: $endpointUrl\n\n"
    }
  }

  get("/plugin-mcp/health") {
    contentType = "application/json; charset=UTF-8"
    """{"status":"ok","protocol":"MCP","transport":"Streamable HTTP"}"""
  }

  // ── JSON-RPC dispatch ─────────────────────────────────────────────────────

  private def sessionIdHeader(): Option[String] =
    Option(request.getHeader("Mcp-Session-Id")).map(_.trim).filter(_.nonEmpty)

  private def isInitializeRequest(body: String): Boolean =
    try {
      val node = mapper.readTree(body)
      node.isObject && node.path("method").asText("") == "initialize"
    } catch {
      case _: Exception => false
    }

  private def handleJsonRpc(account: Account): String = {
    Option(request.getHeader("Content-Type")) match {
      case None =>
        response.setStatus(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE)
        return JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, "missing Content-Type header")
      case Some(contentTypeHeader) =>
        val mediaType = contentTypeHeader.split(";")(0).trim.toLowerCase
        if (mediaType != "application/json") {
          response.setStatus(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE)
          return JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, s"unsupported Content-Type: $contentTypeHeader")
        }
    }

    Option(request.getHeader("Accept")).foreach { accept =>
      val accepted = accept.toLowerCase
      if (!accepted.contains("application/json") && !accepted.contains("text/event-stream") && !accepted.contains("*/*")) {
        response.setStatus(HttpServletResponse.SC_NOT_ACCEPTABLE)
        return JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, s"unsupported Accept header: $accept")
      }
    }

    val body = request.body
    if (body.isEmpty) {
      response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
      return JsonRpc.errorResponse(mapper, None, JsonRpc.ParseError, "empty request body")
    }

    val initializing = isInitializeRequest(body)
    val existingSession = sessionIdHeader().flatMap(id => MCPSessionManager.get(id, account.userName))

    if (!initializing) {
      sessionIdHeader() match {
        case None =>
          response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
          return JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, "missing Mcp-Session-Id header")
        case Some(id) if existingSession.isEmpty =>
          response.setStatus(HttpServletResponse.SC_NOT_FOUND)
          return JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, "unknown or expired Mcp-Session-Id")
        case _ =>
      }
    }

    val headerVersion = Option(request.getHeader("MCP-Protocol-Version"))
    existingSession.foreach { state =>
      headerVersion.foreach { version =>
        if (!MCPProtocol.SupportedVersions.contains(version)) {
          response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
          return JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidParams, s"unsupported MCP-Protocol-Version: $version")
        }
        if (state.protocolVersion != version) {
          response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
          return JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidParams, s"MCP-Protocol-Version '$version' does not match negotiated version '${state.protocolVersion}'")
        }
      }
    }

    JsonRpc.parseRequest(mapper, body) match {
      case Left(err) =>
        val code = if (JsonRpc.isValidJson(mapper, body)) {
          if (initializing) JsonRpc.InvalidParams else JsonRpc.InvalidRequest
        } else JsonRpc.ParseError
        JsonRpc.errorResponse(mapper, None, code, err)

      case Right(req) if req.isNotification =>
        response.setStatus(HttpServletResponse.SC_ACCEPTED)
        existingSession match {
          case Some(state) if req.method == "notifications/initialized" || req.method == "initialized" =>
            if (state.protocolVersion.nonEmpty) state.initialized = true
            ""
          case Some(state) if state.initialized => ""
          case Some(_) if req.method == "notifications/cancelled" => ""
          case Some(_) =>
            JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidRequest, "initialization has not completed")
          case None => ""
        }

      case Right(req) =>
        req.method match {
          case "initialize" =>
            MCPProtocol.negotiate(req.params) match {
              case Right(protocolVersion) =>
                headerVersion.foreach { version =>
                  if (version != protocolVersion) {
                    response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
                    return JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidParams, s"MCP-Protocol-Version '$version' does not match negotiated version '$protocolVersion'")
                  }
                }
                val sessionId = MCPSessionManager.create(account.userName, protocolVersion)
                response.setHeader("Mcp-Session-Id", sessionId)
                JsonRpc.successResponse(mapper, req.id, buildCapabilities(protocolVersion))
              case Left(message) =>
                response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
                JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidParams, message)
            }

          case "initialized" | "notifications/initialized" =>
            existingSession match {
              case Some(state) if state.protocolVersion.nonEmpty =>
                state.initialized = true
                JsonRpc.successResponse(mapper, req.id, mapper.createObjectNode())
              case _ =>
                JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidRequest, "initialize request has not completed")
            }

          case "ping" =>
            existingSession match {
              case Some(_) => JsonRpc.successResponse(mapper, req.id, mapper.createObjectNode())
              case None => JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidRequest, "valid initialization session is required")
            }

          case "tools/list" =>
            existingSession match {
              case Some(state) if state.initialized => JsonRpc.successResponse(mapper, req.id, ToolRegistry.listResult(mapper))
              case _ => JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidRequest, "initialization has not completed")
            }

          case "tools/call" =>
            existingSession match {
              case Some(state) if state.initialized => handleToolCall(account, req)
              case _ => JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidRequest, "initialization has not completed")
            }

          case "resources/list" =>
            existingSession match {
              case Some(state) if state.initialized =>
                val root = mapper.createObjectNode()
                root.set[ObjectNode]("resources", mapper.createArrayNode())
                JsonRpc.successResponse(mapper, req.id, root)
              case _ => JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidRequest, "initialization has not completed")
            }

          case "prompts/list" =>
            existingSession match {
              case Some(state) if state.initialized =>
                val root = mapper.createObjectNode()
                root.set[ObjectNode]("prompts", mapper.createArrayNode())
                JsonRpc.successResponse(mapper, req.id, root)
              case _ => JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidRequest, "initialization has not completed")
            }

          case unknown =>
            JsonRpc.errorResponse(
              mapper, req.id, JsonRpc.MethodNotFound,
              s"unknown method: $unknown"
            )
        }
    }
  }

  private def terminateSession(account: Account): String = {
    sessionIdHeader() match {
      case None =>
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST)
        JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, "missing Mcp-Session-Id header")
      case Some(id) =>
        if (MCPSessionManager.terminate(id, account.userName)) {
          response.setStatus(HttpServletResponse.SC_NO_CONTENT)
          ""
        } else {
          MCPSessionManager.get(id, account.userName) match {
            case None =>
              response.setStatus(HttpServletResponse.SC_NOT_FOUND)
              JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, "unknown or expired Mcp-Session-Id")
            case Some(_) =>
              response.setStatus(HttpServletResponse.SC_NOT_FOUND)
              JsonRpc.errorResponse(mapper, None, JsonRpc.InvalidRequest, "session could not be terminated")
          }
        }
    }
  }

  private def handleToolCall(account: Account, req: JsonRpc.Request): String = {
    val params = req.params.getOrElse(mapper.createObjectNode())
    val toolName = Option(params.get("name")).map(_.asText("")).getOrElse("")
    if (toolName.isEmpty) {
      return JsonRpc.errorResponse(
        mapper, req.id, JsonRpc.InvalidParams, "missing 'name' in params"
      )
    }

    ToolRegistry.find(toolName, mapper) match {
      case None =>
        JsonRpc.errorResponse(
          mapper, req.id, JsonRpc.MethodNotFound,
          s"unknown tool: $toolName"
        )
      case Some(tool) =>
        val args = Option(params.get("arguments")).getOrElse(mapper.createObjectNode())
        try {
          tool.validateArguments(args, mapper)
          val result = tool.execute(args, account, request, mapper)
          JsonRpc.successResponse(mapper, req.id, result)
        } catch {
          case e: ToolAuthorizationException =>
            JsonRpc.errorResponse(mapper, req.id, JsonRpc.McpError, e.getMessage)
          case e: NoSuchElementException =>
            JsonRpc.errorResponse(mapper, req.id, JsonRpc.McpError - 1, e.getMessage)
          case e: IllegalArgumentException =>
            JsonRpc.errorResponse(mapper, req.id, JsonRpc.InvalidParams, e.getMessage)
          case e: Exception =>
            JsonRpc.errorResponse(
              mapper, req.id, JsonRpc.InternalError,
              s"tool execution failed: ${e.getMessage}"
            )
        }
    }
  }

  // ── MCP capabilities ──────────────────────────────────────────────────────

  private def buildCapabilities(protocolVersion: String) = {
    val root         = mapper.createObjectNode()
    val capabilities = mapper.createObjectNode()

    val toolsCap = mapper.createObjectNode()
    toolsCap.put("listChanged", false)
    capabilities.set[ObjectNode]("tools", toolsCap)

    val resourcesCap = mapper.createObjectNode()
    resourcesCap.put("subscribe", false)
    resourcesCap.put("listChanged", false)
    capabilities.set[ObjectNode]("resources", resourcesCap)

    val promptsCap = mapper.createObjectNode()
    promptsCap.put("listChanged", false)
    capabilities.set[ObjectNode]("prompts", promptsCap)

    val serverInfo = mapper.createObjectNode()
    serverInfo.put("name",    "gitbucket-mcp-plugin")
    serverInfo.put("version", PluginVersion.value)

    root.set[ObjectNode]("capabilities", capabilities)
    root.set[ObjectNode]("serverInfo",   serverInfo)
    root.put("protocolVersion", protocolVersion)
    root
  }

  // ── Authentication ────────────────────────────────────────────────────────

  private def withAuth(f: Account => String): String = {
    authenticate() match {
      case None =>
        response.setHeader("WWW-Authenticate", "Basic realm=\"GitBucket MCP\"")
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)
        contentType = "application/json; charset=UTF-8"
        JsonRpc.errorResponse(
          mapper, None, JsonRpc.McpError, "authentication required"
        )
      case Some(account) =>
        f(account)
    }
  }

  /** Extract and validate Basic auth credentials. */
  private def authenticate(): Option[Account] =
    Option(request.getHeader("Authorization")).flatMap { header =>
      if (!MCPController.hasBasicAuthScheme(header)) return None
      try {
        val decoded = new String(Base64.getDecoder.decode(header.drop(6).trim), "UTF-8")
        val colon   = decoded.indexOf(':')
        if (colon < 0) return None
        val username = decoded.substring(0, colon)
        val password = decoded.substring(colon + 1)
        implicit val session = Database.getSession(request)
        val settings = loadSystemSettings()
        authenticate(settings, username, password)
      } catch {
        case _: Exception => None
      }
    }
}

object MCPController {
  private[mcpplugin] def hasBasicAuthScheme(header: String): Boolean =
    header.regionMatches(true, 0, "Basic ", 0, 6)
}
