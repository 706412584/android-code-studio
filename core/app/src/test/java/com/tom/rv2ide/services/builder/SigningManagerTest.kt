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
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 签名管理器的 JVM 部分：用运行单测的这把 JDK 自带的 keytool 真的生成密钥库，再走一遍
 * 打开、校验、导入、导出。设备上的差别只在 keytool 的路径和运行环境，那两样由
 * [SigningManager] 的调用方传入，这里不碰。
 *
 * 这把 JDK 进程内读得了 JKS，所以「IDE 进程读不了、只能靠 keytool」的那条路，这里用
 * [SigningManager.OpenSource] 直接摆出读不了的状态来覆盖。
 */
class SigningManagerTest {

  @Rule @JvmField val temp = TemporaryFolder()

  private val keytool: File =
      File(
          System.getProperty("java.home"),
          "bin/keytool" + if (File.separatorChar == '\\') ".exe" else "",
      )

  private fun request(
      alias: String = "release",
      password: String = "android123",
      years: Int = 25,
      storeType: String = KeystoreInspector.PKCS12,
  ) =
      KeystoreGenerator.Request(
          alias = alias,
          password = password,
          validityYears = years,
          subject = mapOf("CN" to "ACS Test", "O" to "ACS", "C" to "CN"),
          storeType = storeType,
      )

  private fun generateTo(target: File, request: KeystoreGenerator.Request = request()): File {
    val result = KeystoreGenerator.generate(keytool, emptyMap(), target, request)
    assertTrue("keytool failed: ${result.output}", result.isOk)
    return target
  }

  private fun store(): SigningStore = SigningStore(File(temp.root, "signing"))

  /**
   * 用 keytool 造一份旧式 JKS，库密码 `store123`、私钥密码 `key123`：生成器只产 PKCS#12，
   * 私钥密码与库密码不同的密钥库只会从导入那边进来。
   */
  private fun legacyJks(): File {
    val jks = File(temp.root, "legacy.jks")
    runKeytool(
        "-genkeypair", "-keystore", jks.path, "-storetype", "JKS", "-alias", "legacy",
        "-storepass", "store123", "-keypass", "key123", "-dname", "CN=Legacy Key",
        "-validity", "3650", "-keyalg", "RSA", "-keysize", "2048",
    )
    return jks
  }

  /** 一个 IDE 进程读不了的密钥库：条目已知（keytool 列过），之后全靠 keytool。 */
  private fun unreadableByIde(file: File, storePassword: String, vararg aliases: String) =
      SigningManager.OpenSource(file, storePassword.toCharArray(), aliases.toList(), null)

  // ---- 生成 ----

  @Test
  fun generatedKeystoreOpensWithTheChosenPasswordAndCarriesTheRequestedCertificate() {
    val target = generateTo(File(temp.root, "release.p12"))

    val loaded = KeystoreInspector.load(target, "android123".toCharArray())

    assertEquals(KeystoreInspector.PKCS12, loaded.type)
    assertEquals(listOf("release"), loaded.aliases)
    assertTrue(loaded.canUseKey("release", "android123".toCharArray()))
    assertFalse(loaded.canUseKey("release", "wrong".toCharArray()))

    val certificate = loaded.certificate("release")
    // X500Principal.getName() 按 RFC 2253 倒序输出各字段，所以只断言「包含」而不是整串相等。
    val owner = certificate.subjectX500Principal.name
    assertTrue(owner, owner.contains("CN=ACS Test"))
    assertTrue(owner, owner.contains("O=ACS"))
    assertTrue(owner, owner.contains("C=CN"))
    // 有效期按年折算成天，容许闰年带来的几天误差。
    val days = (certificate.notAfter.time - certificate.notBefore.time) / TimeUnit.DAYS.toMillis(1)
    assertEquals(25 * 365.0, days.toDouble(), 10.0)
  }

  @Test
  fun generatesJksThatBothKeytoolAndTheJdkCanOpen() {
    val store = store()

    val library =
        SigningManager.generate(
            store,
            "jks-key",
            request(alias = "jkskey", storeType = KeystoreInspector.JKS),
            keytool,
            emptyMap(),
        )
    val key = library.keys.single()

    assertEquals(KeystoreInspector.JKS, key.storeType)
    assertTrue(key.file.name.endsWith(".jks"))
    val loaded = KeystoreInspector.load(key.file, "android123".toCharArray(), KeystoreInspector.JKS)
    assertEquals(KeystoreInspector.JKS, loaded.type)
    assertEquals(listOf("jkskey"), loaded.aliases)
  }

  @Test
  fun generatesBksWithAPkcs12TwinThatGradleCanOpen() {
    val store = store()

    val library =
        SigningManager.generate(
            store,
            "bks-key",
            request(alias = "bkskey", storeType = KeystoreInspector.BKS),
            keytool,
            emptyMap(),
        )
    val key = library.keys.single()

    assertEquals(KeystoreInspector.BKS, key.storeType)
    assertTrue(key.file.name.endsWith(".bks"))
    // 应用内的完整版 BC 读得了自己写出的 BKS（JVM 与 Android 都没有系统 BKS 提供者）。
    val loaded = KeystoreInspector.load(key.file, "android123".toCharArray())
    assertEquals(KeystoreInspector.BKS, loaded.type)
    assertTrue(loaded.canUseKey("bkskey", "android123".toCharArray()))

    // Gradle 的 JDK 不认 BKS：构建参数必须指向同密钥的 PKCS#12 副本。
    val twin = SigningManager.buildStoreFile(key)
    assertEquals("${key.id}.build.p12", twin.name)
    val p12 = java.security.KeyStore.getInstance(KeystoreInspector.PKCS12)
    twin.inputStream().use { p12.load(it, "android123".toCharArray()) }
    assertTrue(p12.isKeyEntry("bkskey"))

    SigningManager.apply(store, store.load(), key.id)
    val argument = store.buildArguments(null).single()
    val properties = java.util.Properties()
    File(argument.removePrefix("-P${SigningStore.PROPERTY}=")).inputStream().use {
      properties.load(it)
    }
    assertEquals(twin.absolutePath, properties.getProperty("storeFile"))
    assertEquals(KeystoreInspector.PKCS12, properties.getProperty("storeType"))

    // 删除条目时构建副本一并清掉。
    SigningManager.remove(store, store.load(), key.id)
    assertFalse(key.file.exists())
    assertFalse(twin.exists())
  }

  @Test
  fun passwordNeverShowsUpInKeytoolOutput() {
    val result =
        KeystoreGenerator.generate(keytool, emptyMap(), File(temp.root, "k.p12"), request(password = "s3cret-pass"))

    assertTrue(result.isOk)
    assertFalse(result.output.contains("s3cret-pass"))
  }

  @Test
  fun generatorFailsCleanlyWhenKeytoolIsMissing() {
    val target = File(temp.newFolder("out"), "k.p12")

    val result = KeystoreGenerator.generate(File(temp.root, "no-such-keytool"), emptyMap(), target, request())

    assertFalse(result.isOk)
    assertFalse("a half-written keystore must not be left behind", target.exists())
  }

  @Test
  fun distinguishedNameKeepsAttributeOrderAndSkipsBlankParts() {
    val sparse =
        KeystoreGenerator.Request("a", "pw", 1, mapOf("O" to "Org", "CN" to "Someone", "OU" to "  ", "C" to "cn"))

    assertEquals("CN=Someone,O=Org,C=cn", sparse.distinguishedName)
  }

  // ---- 打开 ----

  @Test
  fun wrongPasswordIsReportedAsSigningException() {
    val target = generateTo(File(temp.root, "release.p12"))

    try {
      KeystoreInspector.load(target, "wrong".toCharArray())
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_password_or_format, e.messageRes)
    }
  }

  @Test
  fun missingFileIsReportedAsSigningException() {
    try {
      KeystoreInspector.load(File(temp.root, "ghost.p12"), "x".toCharArray())
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_file_missing, e.messageRes)
      assertEquals("ghost.p12", e.args.single())
    }
  }

  @Test
  fun jksKeystoreIsRecognizedByItsHeaderEvenThoughTheJdkLoadsItAsPkcs12() {
    val jks = legacyJks()

    val loaded = KeystoreInspector.load(jks, "store123".toCharArray())

    assertEquals("JKS", loaded.type)
    assertEquals(listOf("legacy"), loaded.aliases)
    assertTrue(loaded.canUseKey("legacy", "key123".toCharArray()))
    assertFalse("the store password must not open the key", loaded.canUseKey("legacy", "store123".toCharArray()))
  }

  @Test
  fun fingerprintsAreColonSeparatedDigestsOfTheCertificate() {
    val target = generateTo(File(temp.root, "release.p12"))
    val certificate = KeystoreInspector.load(target, "android123".toCharArray()).certificate("release")

    val fingerprints = KeystoreInspector.fingerprints(certificate)

    val expected = { algorithm: String ->
      KeystoreInspector.hex(MessageDigest.getInstance(algorithm).digest(certificate.encoded))
    }
    assertEquals(expected("SHA-1"), fingerprints.sha1)
    assertEquals(expected("SHA-256"), fingerprints.sha256)
    assertTrue(fingerprints.sha1.matches(Regex("([0-9A-F]{2}:){19}[0-9A-F]{2}")))
    assertTrue(fingerprints.sha256.matches(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}")))
  }

  // ---- keytool 兜底 ----

  @Test
  fun keytoolListsOnlyEntriesWithAPrivateKey() {
    val jks = legacyJks()
    val certificate = File(temp.root, "legacy.cer")
    runKeytool("-exportcert", "-keystore", jks.path, "-storepass", "store123", "-alias", "legacy", "-file", certificate.path)
    runKeytool("-importcert", "-keystore", jks.path, "-storepass", "store123", "-alias", "trusted", "-file", certificate.path, "-noprompt")

    // 纯证书条目签不了包；输出按英文解析，不随系统语言变。
    assertEquals(listOf("legacy"), KeystoreImporter.listAliases(keytool, emptyMap(), jks, "store123".toCharArray()))
  }

  @Test
  fun keytoolListingRejectsAWrongPassword() {
    val jks = legacyJks()

    try {
      KeystoreImporter.listAliases(keytool, emptyMap(), jks, "wrong".toCharArray())
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_password_or_format, e.messageRes)
    }
  }

  @Test
  fun keytoolExportsTheCertificateWhenTheIdeProcessCannotReadTheKeystore() {
    val target = generateTo(File(temp.root, "release.p12"))
    val expected = KeystoreInspector.load(target, "android123".toCharArray()).certificate("release")

    val exported =
        KeystoreImporter.exportCertificate(keytool, emptyMap(), target, "android123".toCharArray(), "release")

    assertArrayEquals(expected.encoded, exported.encoded)
    // JKS 的输出前面多一段「专有格式」提示，只认 PEM 那一段。
    val legacy = KeystoreImporter.exportCertificate(keytool, emptyMap(), legacyJks(), "store123".toCharArray(), "legacy")
    assertEquals("CN=Legacy Key", legacy.subjectX500Principal.name)
  }

  // ---- 管理器：生成 / 导入 / 移除 / 应用 ----

  @Test
  fun firstGeneratedKeyBecomesTheAppliedSigning() {
    val store = store()

    val library = SigningManager.generate(store, "我的发布密钥", request(), keytool, emptyMap())

    assertEquals(1, library.keys.size)
    val key = library.keys.single()
    assertEquals("我的发布密钥", key.name)
    assertEquals("release", key.alias)
    assertEquals(library.activeId, key.id)
    assertTrue("keystore must live inside the signing directory", key.file.parentFile == store.dir)
    assertEquals(
        "-P${SigningStore.PROPERTY}=${File(store.dir, "key-${key.id}.properties").absolutePath}",
        store.buildArguments(null).single(),
    )
  }

  @Test
  fun laterGeneratedKeyDoesNotReplaceTheAppliedSigning() {
    val store = store()
    val first = SigningManager.generate(store, "first", request(), keytool, emptyMap())

    val second = SigningManager.generate(store, "second", request(alias = "second"), keytool, emptyMap())

    assertEquals(first.activeId, second.activeId)
    assertEquals(2, second.keys.size)
    assertNotEquals(second.keys[0].id, second.keys[1].id)
  }

  @Test
  fun importCopiesTheKeystoreIntoItsOwnDirectory() {
    val sourceFile = generateTo(File(temp.root, "elsewhere.p12"))
    val store = store()
    val source = SigningManager.openSource(sourceFile, "android123".toCharArray(), keytool, emptyMap())

    assertTrue(source.isCopyable)
    val library =
        SigningManager.import(
            store,
            SigningManager.ImportRequest("导入的密钥", source, "release", "android123".toCharArray()),
            keytool,
            emptyMap(),
        )

    val key = library.keys.single()
    assertEquals("导入的密钥", key.name)
    assertEquals(library.activeId, key.id)
    // PKCS#12 原样复制：源文件之后被删、被改，都不影响签名管理器。
    assertArrayEquals(sourceFile.readBytes(), key.file.readBytes())
    sourceFile.delete()
    assertTrue(
        KeystoreInspector.load(key.file, key.storePassword.toCharArray()).canUseKey(key.alias, key.keyPassword.toCharArray())
    )
  }

  @Test
  fun openingWithAWrongPasswordFailsBeforeAnythingIsWritten() {
    val sourceFile = generateTo(File(temp.root, "elsewhere.p12"))
    val store = store()

    try {
      SigningManager.openSource(sourceFile, "wrong".toCharArray(), keytool, emptyMap())
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_password_or_format, e.messageRes)
    }
    assertTrue(store.load().keys.isEmpty())
  }

  @Test
  fun importConvertsJksToPkcs12WhenOnlyKeytoolCanReadIt() {
    val jks = legacyJks()
    val store = store()

    val library =
        SigningManager.import(
            store,
            SigningManager.ImportRequest("旧库", unreadableByIde(jks, "store123", "legacy"), "legacy", "key123".toCharArray()),
            keytool,
            emptyMap(),
        )

    val key = library.keys.single()
    val imported = KeystoreInspector.load(key.file, "store123".toCharArray())
    assertEquals(KeystoreInspector.PKCS12, imported.type)
    assertEquals(listOf("legacy"), imported.aliases)
    // 转存出来的私钥密码与库密码统一；原来的库密码留着，用户不用重新记一个。
    assertEquals("store123", key.storePassword)
    assertEquals("store123", key.keyPassword)
    assertTrue(imported.canUseKey("legacy", "store123".toCharArray()))
    assertEquals("CN=Legacy Key", imported.certificate("legacy").subjectX500Principal.name)
    // 收进来的永远是副本。
    assertTrue(jks.isFile)
  }

  @Test
  fun importRejectsAWrongKeyPasswordAndLeavesNothingBehind() {
    val jks = legacyJks()
    val store = store()
    val source = SigningManager.openSource(jks, "store123".toCharArray(), keytool, emptyMap())

    try {
      SigningManager.import(
          store,
          SigningManager.ImportRequest("x", source, "legacy", "wrong".toCharArray()),
          keytool,
          emptyMap(),
      )
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_key_password, e.messageRes)
    }
    assertTrue(store.dir.listFiles().orEmpty().isEmpty())
    assertTrue(store.load().keys.isEmpty())
  }

  @Test
  fun keytoolConversionRejectsAWrongKeyPasswordAndLeavesNothingBehind() {
    val jks = legacyJks()
    val store = store()

    try {
      // IDE 进程读不了这个库，密钥密码只能等 keytool 转存时校验。
      SigningManager.import(
          store,
          SigningManager.ImportRequest("x", unreadableByIde(jks, "store123", "legacy"), "legacy", "wrong".toCharArray()),
          keytool,
          emptyMap(),
      )
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_key_password, e.messageRes)
    }
    assertTrue("no half-converted keystore may be left behind", store.dir.listFiles().orEmpty().isEmpty())
    assertTrue(store.load().keys.isEmpty())
  }

  @Test
  fun importRejectsAnAliasTheKeystoreDoesNotHave() {
    val sourceFile = generateTo(File(temp.root, "elsewhere.p12"))
    val store = store()
    val source = SigningManager.openSource(sourceFile, "android123".toCharArray(), keytool, emptyMap())

    try {
      SigningManager.import(
          store,
          SigningManager.ImportRequest("x", source, "ghost", "android123".toCharArray()),
          keytool,
          emptyMap(),
      )
      fail("expected a SigningException")
    } catch (e: SigningException) {
      assertEquals(R.string.signing_error_key_missing, e.messageRes)
      assertEquals("ghost", e.args.single())
    }
  }

  @Test
  fun removingTheAppliedSigningUnappliesItAndDeletesTheFile() {
    val store = store()
    // 先生成的是当前签名，后生成的不抢「应用」；要删的正是被应用的那个。
    SigningManager.generate(store, "only", request(), keytool, emptyMap())
    val library = SigningManager.generate(store, "kept", request(alias = "kept"), keytool, emptyMap())
    val removed = library.keys.single { it.name == "only" }
    assertEquals(removed.id, library.activeId)

    val after = SigningManager.remove(store, library, removed.id)

    assertNull(after.activeId)
    assertEquals(listOf("kept"), after.keys.map { it.name })
    assertTrue(store.buildArguments(null).isEmpty())
    assertFalse(removed.file.exists())
    // 另一个密钥原样保留。
    assertTrue(after.keys.single().file.isFile)
  }

  @Test
  fun unapplyAndReapplyAreReflectedOnDisk() {
    val store = store()
    val library = SigningManager.generate(store, "only", request(), keytool, emptyMap())

    val unapplied = SigningManager.apply(store, library, null)
    assertTrue(unapplied.activeId == null)
    assertTrue(store.buildArguments(null).isEmpty())

    val reapplied = SigningManager.apply(store, unapplied, library.keys.single().id)
    assertEquals(library.keys.single(), store.load().active)
    assertEquals(1, store.buildArguments(null).size)
  }

  private fun runKeytool(vararg arguments: String) {
    val command = listOf(keytool.absolutePath) + arguments
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    assertTrue("keytool failed: $output", process.waitFor(60, TimeUnit.SECONDS))
    assertEquals("keytool failed: $output", 0, process.exitValue())
  }
}
