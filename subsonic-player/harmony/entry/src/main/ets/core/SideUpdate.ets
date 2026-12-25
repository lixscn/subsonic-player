import { http } from '@kit.NetworkKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { util } from '@kit.ArkTS';
import { fileIo as fs } from '@kit.CoreFileKit';

/**
 * 官网侧载版更新核心（仅由 BuildProfile.DISTRIBUTION_CHANNEL === 'website-sideload' 时调用）。
 * 应用市场版不调用本模块、不检查更新。RSA 公钥与 Android/Windows 共用同一发布根。
 */
const UPDATE_PUBLIC_KEY: string = '-----BEGIN PUBLIC KEY-----\n'
  + 'MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAqjutD5FGe2IVNRLFNPv5'
  + 'E6NCRhSbTIouHo6MsOetHfLXnx7PGKKvfR3H7TDEhMHnMb+eqdfQURdHNPrXoPpM'
  + '4f4Zw2qCXQPa25fgF6ovNIT9Lez/Hyy45GNH/s39JmqWLtOCwuscgxZIjvLB2qNe'
  + 'Tp5IA/xeKsaUR6DKnNjIMCLvmk1m6GOzjXwcZx9h9NWUh+B+gBulcBQHAb+j9lmZ'
  + 'BmodQl18TUl1PbSojOWoASrPo1EydLjxTgcWysNJRnMWD1qlE91p3HHfi5c5nL+9'
  + 'Oj3m9saHe0pnHS3Irg3TsuhW+zKdmoLL1jLzU3vTvz7pViQbHIx3UaEUQsw+u9Tf'
  + 'zQTjyF3WLYkEHAIIXT6d3wtUgEx0xPBoU/BE27wsmRSuaeeYawPiPrrp9+ZieTkr'
  + '77qGsoAeT0LjQ2aBgCJmba4Cmykw9S8u41sos+tth1NkO9H2nBuC9RHzFOD1kFs6'
  + 'xgVgtH7pRkvd8dhUhCtTFYDb9s6sKhmgvLGObub2GCahAgMBAAE='
  + '\n-----END PUBLIC KEY-----';

interface SignedEnvelope { keyId: string; payload: string; signature: string; }
interface UpdateArtifact { url: string; sha256: string; size: number; }
interface UpdateMeta { platform: string; versionName: string; versionCode: number; artifact: UpdateArtifact; }
export interface SideUpdateResult { available: boolean; versionName: string; path: string; verified: boolean; }

export class SideUpdate {
  // 独立于音乐服务：GitHub Releases 主源，失败回退官网镜像。
  private static readonly SOURCES: string[] = [
    'https://github.com/lixscn/subsonic-player/releases/latest/download/',
    'https://www.lixs.fun/updates/'
  ];
  private static async get(base: string, path: string): Promise<http.HttpResponse> {
    let req: http.HttpRequest = http.createHttp();
    try {
      let response: http.HttpResponse = await req.request(base.replace(/\/+$/, '') + path, {
        method: http.RequestMethod.GET,
        expectDataType: http.HttpDataType.ARRAY_BUFFER,
        connectTimeout: 10000,
        readTimeout: 90000
      });
      if (response.responseCode !== 200) {
        throw new Error('更新服务 HTTP ' + response.responseCode);
      }
      return response;
    } finally {
      req.destroy();
    }
  }

  private static bytes(result: http.HttpResponse | string | Object | ArrayBuffer): Uint8Array {
    return new Uint8Array(result as ArrayBuffer);
  }

  public static async verifyRsa(payload: ArrayBuffer, signature: ArrayBuffer): Promise<boolean> {
    let generator: cryptoFramework.AsyKeyGenerator = cryptoFramework.createAsyKeyGenerator('RSA3072');
    let keys: cryptoFramework.KeyPair = await generator.convertPemKey(UPDATE_PUBLIC_KEY, null);
    let verifier: cryptoFramework.Verify = cryptoFramework.createVerify('RSA3072|PKCS1|SHA256');
    await verifier.init(keys.pubKey);
    return await verifier.verify({ data: new Uint8Array(payload) }, { data: new Uint8Array(signature) });
  }

  public static async sha256(data: Uint8Array): Promise<string> {
    let md: cryptoFramework.Md = cryptoFramework.createMd('SHA256');
    await md.update({ data: data });
    let out: Uint8Array = (await md.digest()).data;
    let s: string = '';
    for (let i = 0; i < out.length; i++) {
      let h: string = out[i].toString(16);
      s += h.length === 1 ? '0' + h : h;
    }
    return s;
  }

  /**
   * 检查签名清单；有新版本才下载 HAP 并校验 SHA-256。返回本地路径供系统安装器读取。
   * 应用市场版不得调用。普通应用无静默安装权限，最终安装由系统界面确认。
   */
  public static async checkAndDownload(currentVersion: string, cacheDir: string): Promise<SideUpdateResult> {
    let envBytes: Uint8Array = new Uint8Array();
    let sourceBase: string = '';
    let lastError: Error = new Error('官方更新源不可用');
    for (let i = 0; i < SideUpdate.SOURCES.length; i++) {
      try {
        envBytes = SideUpdate.bytes((await SideUpdate.get(SideUpdate.SOURCES[i], 'xingyu-harmony-manifest.json')).result);
        sourceBase = SideUpdate.SOURCES[i];
        break;
      } catch (err) {
        lastError = err instanceof Error ? err : new Error(String(err));
      }
    }
    if (sourceBase.length === 0) {
      throw lastError;
    }
    let helper: util.Base64Helper = new util.Base64Helper();
    let text: string = util.TextDecoder.create('utf-8').decodeWithStream(envBytes);
    let env: SignedEnvelope = JSON.parse(text) as SignedEnvelope;
    if (env.keyId !== 'xingyu-release-2026-rsa3072') {
      throw new Error('未知发布密钥');
    }
    let payloadBytes: Uint8Array = helper.decodeSync(env.payload);
    let sigBytes: Uint8Array = helper.decodeSync(env.signature);
    let valid: boolean = await SideUpdate.verifyRsa(payloadBytes.buffer.slice(0) as ArrayBuffer, sigBytes.buffer.slice(0) as ArrayBuffer);
    if (!valid) {
      throw new Error('更新清单 RSA 验签失败');
    }
    let payloadText: string = util.TextDecoder.create('utf-8').decodeWithStream(payloadBytes);
    let meta: UpdateMeta = JSON.parse(payloadText) as UpdateMeta;
    if (meta.platform !== 'harmony') {
      throw new Error('更新平台不匹配');
    }
    if (meta.versionName === currentVersion) {
      return { available: false, versionName: meta.versionName, path: '', verified: true };
    }
    let hapName: string = meta.artifact.url.substring(meta.artifact.url.lastIndexOf('/') + 1);
    let hapBytes: Uint8Array = new Uint8Array();
    let downloaded: boolean = false;
    for (let i = 0; i < SideUpdate.SOURCES.length && !downloaded; i++) {
      try {
        hapBytes = SideUpdate.bytes((await SideUpdate.get(SideUpdate.SOURCES[i], hapName)).result);
        downloaded = true;
      } catch (err) {
        if (i === SideUpdate.SOURCES.length - 1) {
          throw err as Error;
        }
      }
    }
    if (!downloaded) {
      throw new Error('官方更新包不可用');
    }
    if (hapBytes.byteLength !== meta.artifact.size || (await SideUpdate.sha256(hapBytes)) !== meta.artifact.sha256) {
      throw new Error('HAP 摘要或长度校验失败');
    }
    if (!fs.accessSync(cacheDir)) {
      fs.mkdirSync(cacheDir);
    }
    let path: string = cacheDir + '/xingyu-sideload-' + meta.versionName + '.hap';
    let file: fs.File = fs.openSync(path, fs.OpenMode.CREATE | fs.OpenMode.READ_WRITE | fs.OpenMode.TRUNC);
    try {
      fs.writeSync(file.fd, hapBytes.buffer.slice(0) as ArrayBuffer);
      fs.fsyncSync(file.fd);
    } finally {
      fs.closeSync(file);
    }
    return { available: true, versionName: meta.versionName, path: path, verified: true };
  }
}
