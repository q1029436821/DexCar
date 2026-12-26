//! Capture local call/scan targets before waiting behind other engine input.

pub(crate) const MRKOO_M11PRO_PROFILE: &str = "mrkoo_m11pro";
/// M11PRO 车机实测中把“播放/暂停”误报为 0xb5 的那个面板 HID 设备（日志 device="3"）。
pub(crate) const M11PRO_MEDIA_PANEL_DEVICE: &str = "3";

/// 仅对 `mrkoo_m11pro` 档案下 device="3" 的面板按键把误报的 0xb5（数组下标 4）
/// 归一为 0xcd（PLAY/PAUSE）。不按 usage 全局改写，避免误伤该机型方控或其它 HID
/// 设备上真正的“下一曲”（0xb5）。
/// ISS-03: 已移除 0xb5 -> 0xcd 强制重映射。实测方向盘“下一曲”同样以 device="3"
/// 上报 0xb5，强制改写为 0xcd 会把单按下一曲变成暂停/播放。保留函数签名仅供日志观察。
pub(crate) fn normalize_m11pro_panel_usage(_enabled: bool, _device_uuid: Option<&str>, usage: u32) -> u32 {
    usage
}

pub(crate) struct QueuedKey<T = jni::objects::GlobalRef> {
    pub usage: u32,
    prepared: Option<Option<T>>,
}

impl<T> From<u32> for QueuedKey<T> {
    fn from(usage: u32) -> Self { Self { usage, prepared: None } }
}

impl<T> QueuedKey<T> {
    pub fn receive(usage: u32, local_phone: bool, prepare: impl FnOnce(u32) -> Option<T>) -> Self {
        let needs_target = matches!(usage, 0xb3 | 0xb4) ||
            (local_phone && crate::consumer_hid::is_phone_key(usage));
        Self { usage, prepared: needs_target.then(|| prepare(usage)) }
    }

    pub fn dispatch(self, raw: impl FnOnce(u32), prepared: impl FnOnce(T)) {
        match self.prepared {
            Some(Some(action)) => prepared(action),
            Some(None) => {}, // Failed receipt capture must not bind to a newer call later.
            None => raw(self.usage),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn phone_and_scan_capture_before_queue_and_never_rebind_on_delivery() {
        for usage in [0xb0020, 0xb0026, 0xb3, 0xb4] {
            let queued = QueuedKey::receive(usage, true, |_| Some("original-target"));
            queued.dispatch(|_| panic!("late target capture"), |target| assert_eq!(target, "original-target"));
            QueuedKey::<()>::receive(usage, true, |_| None)
                .dispatch(|_| panic!("unguarded fallback"), |_| panic!("missing action"));
        }
    }

    #[test]
    fn m11pro_pause_compat_preserves_next_track_usage() {
        assert_eq!(0xb5, normalize_m11pro_panel_usage(true, Some("3"), 0xb5));
        assert_eq!(0xb5, normalize_m11pro_panel_usage(false, Some("3"), 0xb5));
        assert_eq!(0xb5, normalize_m11pro_panel_usage(true, Some("4"), 0xb5));
        assert_eq!(0xb5, normalize_m11pro_panel_usage(true, Some("3"), 0xb6));
        assert_eq!(0xcd, normalize_m11pro_panel_usage(true, Some("3"), 0xcd));
        assert_eq!(0xb5, normalize_m11pro_panel_usage(true, None, 0xb5));
    }

    #[test]
    fn native_carwith_phone_voice_console_and_release_keep_existing_routing() {
        for (usage, local) in [(0xb0020, false), (0xb0026, false), (0xcf, true),
            (0x20002, true), (0x100b3, true), (0x100b4, true), (0xb5, true)] {
            QueuedKey::<()>::receive(usage, local, |_| panic!("must keep native route"))
                .dispatch(|actual| assert_eq!(actual, usage), |_| panic!("unexpected preparation"));
        }
    }
}
