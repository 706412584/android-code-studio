package com.tom.rv2ide.utils;

import com.android.apksig.ApkVerifier;
import java.io.File;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/** 必须完整验签后才信任证书；只解析签名块不能证明 APK 未被篡改。 */
public final class UpdateApkVerifier {
  private UpdateApkVerifier() {}

  public static void verify(File apk, int sdk, List<byte[]> installedSigners) throws IOException {
    try {
      ApkVerifier.Result result = new ApkVerifier.Builder(apk)
          .setMinCheckedPlatformVersion(sdk).setMaxCheckedPlatformVersion(sdk).build().verify();
      if (!result.isVerified()) throw new IOException("更新包完整签名验证失败");
      List<byte[]> actual = new ArrayList<>();
      for (X509Certificate cert : result.getSignerCertificates()) actual.add(cert.getEncoded());
      if (actual.isEmpty() || installedSigners.isEmpty()
          || !encoded(actual).equals(encoded(installedSigners))) {
        throw new IOException("更新包签名与当前安装的 ACS 不一致，已拒绝安装；请勿卸载应用");
      }
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException("无法验证更新包签名", e);
    }
  }

  private static List<String> encoded(List<byte[]> signers) {
    List<String> result = new ArrayList<>();
    for (byte[] signer : signers) result.add(Base64.getEncoder().encodeToString(signer));
    Collections.sort(result);
    return result;
  }

  public static void checkMetadata(String installedPackage, long installedVersion,
      String archivePackage, long archiveVersion, long expectedVersion) throws IOException {
    if (!installedPackage.equals(archivePackage)) throw new IOException("更新包包名不是当前 ACS");
    if (archiveVersion != expectedVersion || archiveVersion <= installedVersion) {
      throw new IOException("更新包版本与目标不符或不高于当前版本");
    }
  }
}
