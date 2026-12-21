import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { ServerConfig } from '../model/Models';

const STORE_NAME: string = 'subsonic_player_native';
const KEY_SERVER: string = 'server_config_json';

/** 原生 Preferences 持久化服务器配置（随应用卸载清除，位于应用沙箱）。 */
export class ConfigStore {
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
