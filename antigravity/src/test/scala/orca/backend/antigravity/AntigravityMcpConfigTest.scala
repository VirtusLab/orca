package orca.backend.antigravity

import orca.concurrency.resourceScope
import orca.testkit.TempDirs
import orca.testkit.Effects.given

class AntigravityMcpConfigTest extends munit.FunSuite:

  private def configFile(workDir: os.Path): os.Path =
    workDir / ".agents" / "mcp_config.json"

  test("withOrca adds a url entry with the ask_user timeout"):
    assertEquals(
      AntigravityMcpConfig.withOrca("{}", "http://127.0.0.1:5/mcp"),
      """{"mcpServers":{"orca":{"url":"http://127.0.0.1:5/mcp","timeoutSeconds":3600}}}"""
    )

  test("register keeps the user's servers and restores the file's bytes"):
    val workDir = TempDirs.dir()
    val original = """{"mcpServers":{"github":{"url":"http://gh/mcp"}}}"""
    os.write(configFile(workDir), original, createFolders = true)
    resourceScope:
      AntigravityMcpConfig.register(workDir, "http://127.0.0.1:5/mcp")
      val during = os.read(configFile(workDir))
      assert(during.contains("github") && during.contains("orca"), during)
    assertEquals(os.read(configFile(workDir)), original)

  test("the restore removes .agents when it held only a stale orca entry"):
    val workDir = TempDirs.dir()
    os.write(
      configFile(workDir),
      """{"mcpServers":{"orca":{"url":"http://127.0.0.1:1/mcp","timeoutSeconds":1}}}""",
      createFolders = true
    )
    resourceScope:
      AntigravityMcpConfig.register(workDir, "http://127.0.0.1:5/mcp")
    assert(!os.exists(workDir / ".agents"), os.list(workDir))

  /** Registers and restores over `original`, returning the file afterwards. */
  private def restoredAfterTurn(original: String): String =
    val workDir = TempDirs.dir()
    os.write(configFile(workDir), original, createFolders = true)
    resourceScope:
      AntigravityMcpConfig.register(workDir, "http://127.0.0.1:5/mcp")
    os.read(configFile(workDir))

  test("the restore keeps a user's orca entry pointing off the loopback host"):
    val original =
      """{"mcpServers":{"orca":{"url":"http://example.com/mcp","timeoutSeconds":1}}}"""
    assertEquals(restoredAfterTurn(original), original)

  test("the restore keeps a user's orca entry with extra fields"):
    val original =
      """{"mcpServers":{"orca":{"url":"http://127.0.0.1:1/mcp","timeoutSeconds":1,"headers":{}}}}"""
    assertEquals(restoredAfterTurn(original), original)
