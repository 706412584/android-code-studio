/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.services.builder

import com.tom.rv2ide.R
import java.io.File
import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SigningStoreTest {

  @Rule @JvmField val temp = TemporaryFolder()

  private fun store(): SigningStore = SigningStore(File(temp.root, "signing"))

  /** 在 [store] 的目录下放一个假的密钥库文件，返回指向它的条目。 */
  private fun key(store: SigningStore, id: String, password: String = "pw"): SigningKey {
    assertTrue("cannot create the signing directory", store.dir.mkdirs() || store.dir.isDirectory)
    val file = File(store.dir, "$id.p12")
    file.writeText("keystore:$id")
    return SigningKey(
        id = id,
        name = "签名 $id",
        file = file,
        storeType = KeystoreInspector.PKCS12,
        storePassword = password,
        alias = "alias-$id",
        keyPassword = password,
    )
  }

  /** 同一个测试里多次取到的是同一个工程目录（TemporaryFolder 不允许重名）。 */
  private val defaultProject by lazy { temp.newFolder("project") }

  private fun project(): File = defaultProject

  private fun exportedProperty(argument: String, name: String): String? {
    val properties = Properties()
    File(argument.removePrefix("-P${SigningStore.PROPERTY}=")).inputStream().use { properties.load(it) }
    return properties.getProperty(name)
  }

  @Test
  fun emptyDirectoryLoadsAsEmptyLibrary() {
    val store = store()

    assertTrue(store.load().keys.isEmpty())
    assertNull(store.load().activeId)
    assertTrue(store.buildArguments(null).isEmpty())
    assertTrue(store.buildArguments(project()).isEmpty())
    assertNull(store.projectChoice(project()))
  }

  @Test
  fun libraryRoundTripsThroughJson() {
    val store = store()
    val first = key(store, "a")
    val second = key(store, "b", "p=w\\d 中文")
    store.save(SigningLibrary(listOf(first, second), second.id))

    val loaded = store.load()

    assertEquals(listOf(first, second), loaded.keys)
    assertEquals(second, loaded.active)
    // 重新读一遍仍然一致：写出的是完整文件，而不是只有内存里那份。
    assertEquals(loaded, store.load())
  }

  @Test
  fun appliedKeyIsExportedForGradleWithSpecialCharactersIntact() {
    val store = store()
    val tricky = key(store, "k", "a=b\\c\r\nd 中文")
    store.save(SigningLibrary(listOf(tricky), tricky.id))

    val argument = store.buildArguments(null).single()

    assertEquals(tricky.file.absolutePath, exportedProperty(argument, "storeFile"))
    assertEquals(tricky.storePassword, exportedProperty(argument, "storePassword"))
    assertEquals(tricky.alias, exportedProperty(argument, "keyAlias"))
    assertEquals(tricky.storePassword, exportedProperty(argument, "keyPassword"))
    assertEquals(KeystoreInspector.PKCS12, exportedProperty(argument, "storeType"))
  }

  @Test
  fun buildArgumentsAppearOnlyWhileASigningIsApplied() {
    val store = store()
    val only = key(store, "only")

    store.save(SigningLibrary(listOf(only), only.id))
    assertEquals(
        "-P${SigningStore.PROPERTY}=${File(store.dir, "key-only.properties").absolutePath}",
        store.buildArguments(null).single(),
    )

    store.save(SigningLibrary(listOf(only), null))
    assertTrue(store.buildArguments(null).isEmpty())
  }

  @Test
  fun activeSigningWhoseFileIsGoneIsNotExported() {
    val store = store()
    val lost = key(store, "lost")
    lost.file.delete()

    store.save(SigningLibrary(listOf(lost), lost.id))

    // 否则每次构建都会卡在解析一个不存在的密钥库上。
    assertTrue(store.buildArguments(null).isEmpty())
    // 条目本身还在列表里，用户能看到并删除或重新导入。
    assertEquals(lost, store.load().active)
  }

  // ---- 工程单独指定 ----

  @Test
  fun projectChoiceOverridesTheGlobalSigning() {
    val store = store()
    val global = key(store, "global")
    val own = key(store, "own")
    store.save(SigningLibrary(listOf(global, own), global.id))
    val project = project()

    store.setProjectChoice(project, own.id)

    assertEquals(own.id, store.projectChoice(project))
    assertEquals(own.file.absolutePath, exportedProperty(store.buildArguments(project).single(), "storeFile"))
    // 别的工程没有单独指定（跟随全局），不带工程的调用方也照样用全局。
    assertNull(store.projectChoice(temp.newFolder("other")))
    assertEquals(global.file.absolutePath, exportedProperty(store.buildArguments(null).single(), "storeFile"))
  }

  @Test
  fun projectCanOptOutOfSigning() {
    val store = store()
    val global = key(store, "global")
    store.save(SigningLibrary(listOf(global), global.id))
    val project = project()

    store.setProjectChoice(project, SigningStore.PROJECT_NONE)

    assertEquals(SigningStore.PROJECT_NONE, store.projectChoice(project))
    assertTrue(store.buildArguments(project).isEmpty())
    assertTrue("other projects keep following the global signing", store.buildArguments(temp.newFolder("other")).isNotEmpty())

    // 取消单独指定后回到跟随全局。
    store.setProjectChoice(project, null)
    assertNull(store.projectChoice(project))
    assertTrue(store.buildArguments(project).isNotEmpty())
  }

  @Test
  fun projectChoiceSurvivesRestartAndAlternatePaths() {
    val store = store()
    val global = key(store, "global")
    val own = key(store, "own")
    store.save(SigningLibrary(listOf(global, own), global.id))
    store.setProjectChoice(project(), own.id)

    // 新建的 store 实例从盘上读回来；同一个工程换一种路径写法也算同一个。
    val reopened = SigningStore(store.dir)

    assertEquals(own.id, reopened.projectChoice(File(temp.root, "project/../project")))
    assertNull(reopened.projectChoice(temp.newFolder("another")))
  }

  @Test
  fun projectChoiceIsDroppedWhenItsKeyIsRemoved() {
    val store = store()
    val global = key(store, "global")
    val own = key(store, "own")
    val project = project()
    store.save(SigningLibrary(listOf(global, own), global.id))
    store.setProjectChoice(project, own.id)

    store.save(SigningLibrary(listOf(global), global.id))

    assertNull(store.projectChoice(project))
    assertEquals(global.file.absolutePath, exportedProperty(store.buildArguments(project).single(), "storeFile"))
    assertFalse(File(store.dir, "key-own.properties").exists())
    assertTrue(File(store.dir, "key-global.properties").isFile)
  }

  @Test
  fun choosingAnUnknownKeyIsRejected() {
    val store = store()
    store.save(SigningLibrary(listOf(key(store, "only")), null))

    try {
      store.setProjectChoice(project(), "ghost")
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_key_missing, e.messageRes)
      assertEquals("ghost", e.args.single())
    }
    assertNull(store.projectChoice(project()))
  }
}
