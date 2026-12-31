package com.decibelmeter.app;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.text.TextUtils;

/**
 * AudioDeviceInfo 的可读名字。分贝仪与声音回路延时两页都要显示，且回路延时还要显示
 * 输出设备（耳机、内置喇叭、A2DP……），原来只有输入那半张表，所以抽出来共用。
 */
final class DeviceLabels {

    private DeviceLabels() {
    }

    /** 类型名 + 产品名，产品名为空时只给类型。null 返回「未知」。 */
    static String of(Context ctx, AudioDeviceInfo d) {
        if (d == null) {
            return ctx.getString(R.string.unknown);
        }
        String type;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: type = ctx.getString(R.string.type_builtin_mic); break;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: type = ctx.getString(R.string.type_wired_headset); break;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: type = ctx.getString(R.string.type_wired_headphones); break;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: type = ctx.getString(R.string.type_bluetooth_sco); break;
            case AudioDeviceInfo.TYPE_BLE_HEADSET: type = ctx.getString(R.string.type_ble_headset); break;
            case AudioDeviceInfo.TYPE_BLE_SPEAKER: type = ctx.getString(R.string.type_ble_speaker); break;
            case AudioDeviceInfo.TYPE_USB_HEADSET: type = ctx.getString(R.string.type_usb_headset); break;
            case AudioDeviceInfo.TYPE_USB_DEVICE: type = ctx.getString(R.string.type_usb_device); break;
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: type = ctx.getString(R.string.type_usb_accessory); break;
            case AudioDeviceInfo.TYPE_FM_TUNER: type = ctx.getString(R.string.type_fm); break;
            case AudioDeviceInfo.TYPE_TV_TUNER: type = ctx.getString(R.string.type_tv); break;
            case AudioDeviceInfo.TYPE_TELEPHONY: type = ctx.getString(R.string.type_telephony); break;
            case AudioDeviceInfo.TYPE_AUX_LINE: type = ctx.getString(R.string.type_aux_line); break;
            case AudioDeviceInfo.TYPE_REMOTE_SUBMIX: type = ctx.getString(R.string.type_remote_submix); break;
            // 以下都是输出侧才会出现的类型
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: type = ctx.getString(R.string.type_builtin_speaker); break;
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: type = ctx.getString(R.string.type_earpiece); break;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: type = ctx.getString(R.string.type_bluetooth_a2dp); break;
            case AudioDeviceInfo.TYPE_DOCK: type = ctx.getString(R.string.type_dock); break;
            case AudioDeviceInfo.TYPE_BLE_BROADCAST: type = ctx.getString(R.string.type_ble_broadcast); break;
            case AudioDeviceInfo.TYPE_HEARING_AID: type = ctx.getString(R.string.type_hearing_aid); break;
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case AudioDeviceInfo.TYPE_HDMI_EARC: type = ctx.getString(R.string.type_hdmi); break;
            default: type = ctx.getString(R.string.type_unknown, d.getType()); break;
        }
        CharSequence product = d.getProductName();
        return TextUtils.isEmpty(product) ? type : type + " · " + product;
    }

    /** 蓝牙输出要走通话模式才有麦克风，而通话模式的回声消除会抵消测试音。 */
    static boolean isBluetooth(AudioDeviceInfo d) {
        if (d == null) {
            return false;
        }
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_BLE_BROADCAST:
            case AudioDeviceInfo.TYPE_HEARING_AID:
                return true;
            default:
                return false;
        }
    }
}
