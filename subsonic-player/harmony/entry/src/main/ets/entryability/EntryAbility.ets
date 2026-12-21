import { AbilityConstant, UIAbility, Want } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { playerController } from '../core/PlayerController';

const DOMAIN: number = 0x0000;
const TAG: string = 'SubsonicHOS';

export default class EntryAbility extends UIAbility {
  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    hilog.info(DOMAIN, TAG, 'EntryAbility onCreate');
    playerController.setContext(this.context);
  }

  onDestroy(): void {
    playerController.releaseAll().catch((err: BusinessError) => {
      hilog.error(DOMAIN, TAG, 'releaseAll failed: %{public}s', err.message);
    });
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.loadContent('pages/Index', (err: BusinessError) => {
      if (err.code !== 0) {
        hilog.error(DOMAIN, TAG, 'loadContent failed: %{public}s', JSON.stringify(err));
        return;
      }
      hilog.info(DOMAIN, TAG, 'loadContent succeeded');
      this.applyDarkWindow(windowStage);
    });
  }

  /**
   * 在页面加载完成后设置窗口底色、深色状态栏和导航区以及浅色系统图标。
   * 保留系统安全区，页面内容不会顶进状态栏；窗口底色与页面背景一致，避免启动或切换时闪白。
   */
  private applyDarkWindow(windowStage: window.WindowStage): void {
    try {
      const mainWindow: window.Window = windowStage.getMainWindowSync();
      mainWindow.setWindowBackgroundColor('#0B1114');
      mainWindow.setWindowSystemBarProperties({
        statusBarColor: '#0B1114',
        navigationBarColor: '#0B1114',
        statusBarContentColor: '#EEF6F4',
        navigationBarContentColor: '#EEF6F4',
        enableStatusBarAnimation: false,
        enableNavigationBarAnimation: false
      }).catch((error: BusinessError) => {
        hilog.warn(DOMAIN, TAG, 'setWindowSystemBarProperties failed: %{public}s', error.message);
      });
    } catch (err) {
      const error = err as BusinessError;
      hilog.warn(DOMAIN, TAG, 'applyDarkWindow failed: %{public}s', error.message);
    }
  }
}
