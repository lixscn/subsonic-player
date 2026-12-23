import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { ServerConfig } from '../model/Models';

const STORE_NAME: string = 'subsonic_player_native';
const KEY_SERVER: string = 'server_config_json';
const KEY_PRIVACY_CONSENT: string = 'privacy_consent_version';
const PRIVACY_VERSION: string = '2026-12-23';

/** 原生 Preferences 持久化服务器配置（随应用卸载清除，位于应用沙箱）。 */
export class ConfigStore {
  /** 是否已明确同意当前版本隐私政策；未同意前不得连接服务器或保存账号。 */
  static async hasPrivacyConsent(context: common.UIAbilityContext): Promise<boolean> {
    try {
      let store: preferences.Preferences = await preferences.getPreferences(context, STORE_NAME);
      let raw: preferences.ValueType = await store.get(KEY_PRIVACY_CONSENT, '');
      return (raw as string) === PRIVACY_VERSION;
    } catch (err) {
      return false;
    }
  }

  /** 保存用户主动同意隐私政策的版本记录。 */
  static async acceptPrivacy(context: common.UIAbilityContext): Promise<boolean> {
    try {
      let store: preferences.Preferences = await preferences.getPreferences(context, STORE_NAME);
      await store.put(KEY_PRIVACY_CONSENT, PRIVACY_VERSION);
      await store.flush();
      return true;
    } catch (err) {
      return false;
    }
  }

  static async load(context: common.UIAbilityContext): Promise<ServerConfig | null> {
    try {
      let store: preferences.Preferences = await preferences.getPreferences(context, STORE_NAME);
      let raw: preferences.ValueType = await store.get(KEY_SERVER, '');
      let text: string = raw as string;
      if (text.length === 0) {
        return null;
      }
      return JSON.parse(text) as ServerConfig;
    } catch (err) {
      return null;
    }
  }

  static async save(context: common.UIAbilityContext, config: ServerConfig): Promise<boolean> {
    try {
      let store: preferences.Preferences = await preferences.getPreferences(context, STORE_NAME);
      await store.put(KEY_SERVER, JSON.stringify(config));
      await store.flush();
      return true;
    } catch (err) {
      return false;
    }
  }
}
