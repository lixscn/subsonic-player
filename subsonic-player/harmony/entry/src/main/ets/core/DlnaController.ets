import { http, socket } from '@kit.NetworkKit';
import { Song } from '../model/Models';

const SSDP_ADDRESS: string = '239.255.255.250';
const SSDP_PORT: number = 1900;
const AVT_SERVICE: string = 'urn:schemas-upnp-org:service:AVTransport:1';
const RCS_SERVICE: string = 'urn:schemas-upnp-org:service:RenderingControl:1';

/** 局域网内支持 AVTransport 的 DLNA/UPnP 媒体渲染器。 */
export class DlnaDevice {
  name: string = '';
  model: string = '';
  udn: string = '';
  location: string = '';
  avTransportControl: string = '';
  renderingControl: string = '';
}

/**
 * 原生 HarmonyOS DLNA / UPnP AV 投放控制器（无第三方依赖）。
 * SSDP 组播发现 MediaRenderer，读取设备描述后调用 AVTransport 的
 * SetAVTransportURI / Play / Pause / Stop。媒体由音箱或电视直接从用户自己的服务器拉流。
 */
export class DlnaController {
  private control: string = '';
  private castingDevice: DlnaDevice | null = null;
  private playing: boolean = false;

  isCasting(): boolean {
    return this.castingDevice !== null;
  }

  isRemotePlaying(): boolean {
    return this.playing;
  }

  private sleep(ms: number): Promise<void> {
    return new Promise<void>((resolve) => {
      setTimeout(() => {
        resolve();
      }, ms);
    });
  }

  private decodeAscii(buffer: ArrayBuffer): string {
    const bytes: Uint8Array = new Uint8Array(buffer);
    let text: string = '';
    for (let i: number = 0; i < bytes.length; i++) {
      text += String.fromCharCode(bytes[i]);
    }
    return text;
  }

  private xmlUnescape(value: string): string {
    return value.replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"')
      .replace(/&apos;/g, '\'').replace(/&amp;/g, '&').trim();
  }

  private xmlEscape(value: string): string {
    return value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&apos;');
  }

  private firstTag(xml: string, tag: string): string {
    const re: RegExp = new RegExp('<' + tag + '(?:\\s[^>]*)?>([\\s\\S]*?)</' + tag + '>', 'i');
    const m: RegExpMatchArray | null = xml.match(re);
    return m !== null ? this.xmlUnescape(m[1]) : '';
  }

  private absoluteControl(location: string, value: string): string {
    const trimmed: string = value.trim();
    if (trimmed.indexOf('http://') === 0 || trimmed.indexOf('https://') === 0) {
      return trimmed;
    }
    const origin: RegExpMatchArray | null = location.match(/^https?:\/\/[^\/]+/i);
    if (origin === null) {
      return '';
    }
    return trimmed.indexOf('/') === 0 ? origin[0] + trimmed : origin[0] + '/' + trimmed;
  }

  private async httpGetText(url: string): Promise<string> {
    const request: http.HttpRequest = http.createHttp();
    try {
      const response: http.HttpResponse = await request.request(url, {
        method: http.RequestMethod.GET,
        connectTimeout: 3500,
        readTimeout: 3500,
        usingCache: false
      });
      if (response.responseCode !== 200) {
        return '';
      }
      return response.result as string;
    } catch (err) {
      return '';
    } finally {
      request.destroy();
    }
  }

  private async describe(location: string): Promise<DlnaDevice | null> {
    const xml: string = await this.httpGetText(location);
    if (xml.length === 0) {
      return null;
    }
    const device: DlnaDevice = new DlnaDevice();
    device.location = location;
    device.udn = this.firstTag(xml, 'UDN');
    device.name = this.firstTag(xml, 'friendlyName');
    device.model = this.firstTag(xml, 'modelName');
    const services: RegExpMatchArray | null = xml.match(/<service(?:\s[^>]*)?>[\s\S]*?<\/service>/gi);
    if (services === null) {
      return null;
    }
    for (let i: number = 0; i < services.length; i++) {
      const block: string = services[i];
      const type: string = this.firstTag(block, 'serviceType');
      const control: string = this.absoluteControl(location, this.firstTag(block, 'controlURL'));
      if (type.indexOf('service:AVTransport:') >= 0) {
        device.avTransportControl = control;
      } else if (type.indexOf('service:RenderingControl:') >= 0) {
        device.renderingControl = control;
      }
    }
    if (device.avTransportControl.length === 0) {
      return null;
    }
    if (device.name.length === 0) {
      device.name = device.model.length > 0 ? device.model : 'DLNA 设备';
    }
    return device;
  }

  /** 发送两轮 SSDP M-SEARCH，解析可用的 MediaRenderer；无设备时返回空数组。 */
  async discover(): Promise<DlnaDevice[]> {
    const locations: string[] = [];
    let udp: socket.MulticastSocket | null = null;
    try {
      udp = socket.constructMulticastSocketInstance();
      await udp.bind({ address: '0.0.0.0', port: 0, family: 1 });
      await udp.setMulticastTTL(2);
      udp.on('message', (info: socket.SocketMessageInfo) => {
        const response: string = this.decodeAscii(info.message);
        const lines: string[] = response.split(/\r?\n/);
        for (let i: number = 0; i < lines.length; i++) {
          const line: string = lines[i].trim();
          if (line.toUpperCase().indexOf('LOCATION:') === 0) {
            const location: string = line.substring(9).trim();
            if (location.length > 0 && locations.indexOf(location) < 0) {
              locations.push(location);
            }
          }
        }
      });
      const search: string = 'M-SEARCH * HTTP/1.1\r\nHOST: ' + SSDP_ADDRESS + ':1900\r\n'
        + 'MAN: "ssdp:discover"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n'
        + 'USER-AGENT: LixsMusic/1.0.1 UPnP/1.1\r\n\r\n';
      for (let round: number = 0; round < 3; round++) {
        await udp.send({ address: { address: SSDP_ADDRESS, port: SSDP_PORT, family: 1 }, data: search });
        await this.sleep(800);
      }
      await this.sleep(600);
    } catch (err) {
      // 无可用局域网、组播受限或没有设备时，界面展示可理解的空状态而不是崩溃。
      return [];
    } finally {
      if (udp !== null) {
        try {
          udp.off('message');
          udp.close();
        } catch (err) {
        }
      }
    }
    const devices: DlnaDevice[] = [];
    for (let i: number = 0; i < locations.length; i++) {
      const device: DlnaDevice | null = await this.describe(locations[i]);
      if (device !== null) {
        let duplicate: boolean = false;
        for (let j: number = 0; j < devices.length; j++) {
          if ((device.udn.length > 0 && devices[j].udn === device.udn) || devices[j].location === device.location) {
            duplicate = true;
            break;
          }
        }
        if (!duplicate) {
          devices.push(device);
        }
      }
    }
    return devices;
  }

  private soapEnvelope(service: string, action: string, args: string): string {
    return '<?xml version="1.0" encoding="utf-8"?>'
      + '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
      + '<s:Body><u:' + action + ' xmlns:u="' + service + '">' + args + '</u:' + action + '></s:Body></s:Envelope>';
  }

  private async soap(control: string, service: string, action: string, args: string): Promise<boolean> {
    if (control.length === 0) {
      return false;
    }
    const request: http.HttpRequest = http.createHttp();
    try {
      const headers: Record<string, string> = {
        'Content-Type': 'text/xml; charset="utf-8"',
        'SOAPACTION': '"' + service + '#' + action + '"'
      };
      const response: http.HttpResponse = await request.request(control, {
        method: http.RequestMethod.POST,
        header: headers,
        extraData: this.soapEnvelope(service, action, args),
        connectTimeout: 4500,
        readTimeout: 6500,
        usingCache: false
      });
      return response.responseCode >= 200 && response.responseCode < 300;
    } catch (err) {
      return false;
    } finally {
      request.destroy();
    }
  }

  private avArgs(extra: string): string {
    return '<InstanceID>0</InstanceID>' + extra;
  }

  /** 将当前曲目推送到选定设备，成功后音箱/电视直接向用户自己的音乐服务器拉流。 */
  async cast(song: Song, streamUrl: string, device: DlnaDevice): Promise<void> {
    if (streamUrl.length === 0) {
      throw new Error('当前歌曲没有可投放的音频地址');
    }
    const didl: string = '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
      + 'xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">'
      + '<item id="lixs-' + this.xmlEscape(song.id) + '" parentID="0" restricted="1">'
      + '<dc:title>' + this.xmlEscape(song.title) + '</dc:title>'
      + '<dc:creator>' + this.xmlEscape(song.artist) + '</dc:creator>'
      + '<upnp:class>object.item.audioItem.musicTrack</upnp:class></item></DIDL-Lite>';
    const setOk: boolean = await this.soap(device.avTransportControl, AVT_SERVICE, 'SetAVTransportURI',
      this.avArgs('<CurrentURI>' + this.xmlEscape(streamUrl) + '</CurrentURI><CurrentURIMetaData>' + this.xmlEscape(didl) + '</CurrentURIMetaData>'));
    if (!setOk) {
      throw new Error('投放设备拒绝了媒体地址，请确认手机与设备在同一局域网');
    }
    const playOk: boolean = await this.soap(device.avTransportControl, AVT_SERVICE, 'Play', this.avArgs('<Speed>1</Speed>'));
    if (!playOk) {
      throw new Error('设备已接收曲目，但启动播放失败');
    }
    this.castingDevice = device;
    this.control = device.avTransportControl;
    this.playing = true;
  }

  async pauseRemote(): Promise<boolean> {
    if (this.control.length === 0) {
      return this.playing;
    }
    const ok: boolean = await this.soap(this.control, AVT_SERVICE, 'Pause', this.avArgs(''));
    if (ok) {
      this.playing = false;
    }
    return this.playing;
  }

  async resumeRemote(): Promise<boolean> {
    if (this.control.length === 0) {
      return this.playing;
    }
    const ok: boolean = await this.soap(this.control, AVT_SERVICE, 'Play', this.avArgs('<Speed>1</Speed>'));
    if (ok) {
      this.playing = true;
    }
    return this.playing;
  }

  async toggleRemote(): Promise<boolean> {
    return this.playing ? this.pauseRemote() : this.resumeRemote();
  }

  /** 停止远端并释放投放状态；本地播放器由页面决定是否恢复。 */
  async stop(): Promise<void> {
    if (this.control.length > 0) {
      await this.soap(this.control, AVT_SERVICE, 'Stop', this.avArgs(''));
    }
    this.control = '';
    this.castingDevice = null;
    this.playing = false;
  }
}
