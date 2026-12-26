package com.newsrx.mcpplugin.tools

import gitbucket.core.model.Issue
import org.junit.runner.RunWith
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import java.util.Date

@RunWith(classOf[JUnitRunner])
class IssueTargetSpec extends AnyFunSuite with Matchers {
  private def issue(isPullRequest: Boolean): Issue =
    Issue(
      "alice", "project", 12, "alice", None, None,
      "A task", None, closed = false, new Date(0L), new Date(0L),
      isPullRequest = isPullRequest
    )

  test("requireRegularIssue accepts a regular issue") {
    val regularIssue = issue(isPullRequest = false)

    IssueTarget.requireRegularIssue("alice", "project", 12, regularIssue) shouldBe regularIssue
  }

  test("requireRegularIssue rejects a pull request with a clear invalid-target error") {
    val exception = intercept[IllegalArgumentException] {
      IssueTarget.requireRegularIssue("alice", "project", 12, issue(isPullRequest = true))
    }

    exception.getMessage shouldBe "issue #12 in alice/project is a pull request"
  }
}
