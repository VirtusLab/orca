package orca.backend.cursor

import orca.testkit.TempDirs

class CursorProfileTest extends munit.FunSuite:

  test("CURSOR_CONFIG_DIR takes precedence over XDG_CONFIG_HOME"):
    val workDir = TempDirs.dir()
    val profile = workDir / "cursor profile"
    val env = Map(
      "CURSOR_CONFIG_DIR" -> profile.toString,
      "XDG_CONFIG_HOME" -> (workDir / "xdg").toString
    )
    assertEquals(
      CursorProfile.chatsRoot(workDir, env.get, TempDirs.dir()),
      profile / "chats"
    )

  test(
    "XDG_CONFIG_HOME selects its cursor subdirectory for blank Cursor config"
  ):
    val workDir = TempDirs.dir()
    val xdg = workDir / "xdg"
    val env =
      Map("CURSOR_CONFIG_DIR" -> " \t", "XDG_CONFIG_HOME" -> xdg.toString)
    assertEquals(
      CursorProfile.chatsRoot(workDir, env.get, TempDirs.dir()),
      xdg / "cursor" / "chats"
    )

  test("without profile overrides Cursor uses the home config directory"):
    val home = TempDirs.dir()
    assertEquals(
      CursorProfile.chatsRoot(os.root, _ => None, home),
      home / ".cursor" / "chats"
    )

  test("a relative Cursor profile path resolves from the physical checkout"):
    val root = TempDirs.dir()
    val workDir = root / "physical" / "checkout"
    os.makeDir.all(workDir)
    val alias = root / "alias"
    os.symlink(alias, workDir)
    val env = Map("CURSOR_CONFIG_DIR" -> "../profile ")
    val checkout = os.Path(workDir.toNIO.toRealPath())
    assertEquals(
      CursorProfile.chatsRoot(alias, env.get, TempDirs.dir()),
      checkout / os.up / "profile " / "chats"
    )
