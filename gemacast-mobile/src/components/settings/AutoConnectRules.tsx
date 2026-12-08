import { useCallback, useEffect, useState } from 'react';
import { RefreshCw, Wifi, Headphones } from 'lucide-react';
import { tauriBridge, type AutoConnectState } from '../../core/tauri-bridge';
import { useAppStore } from '../../stores/app-store';
import { useToastStore } from '../../stores/toast-store';

function parseState(raw: string): AutoConnectState | null {
  try {
    return JSON.parse(raw) as AutoConnectState;
  } catch {
    return null;
  }
}

export function AutoConnectRules({ drawerOpen }: { drawerOpen: boolean }) {
  const autoReconnect = useAppStore((s) => s.settings.autoReconnect);
  const [info, setInfo] = useState<AutoConnectState | null>(null);
  const [busy, setBusy] = useState(false);

  const refresh = useCallback(async () => {
    try {
      const raw = await tauriBridge.getAutoConnectState();
      const parsed = parseState(raw);
      if (parsed) setInfo(parsed);
    } catch {
      // Non-Android or early init
    }
  }, []);

  useEffect(() => {
    if (!drawerOpen || !autoReconnect) return;
    void refresh();
    const timer = setInterval(() => void refresh(), 2000);
    return () => clearInterval(timer);
  }, [drawerOpen, autoReconnect, refresh]);

  if (!autoReconnect) return null;

  const runAction = async (fn: () => Promise<string>, okMsg: string) => {
    setBusy(true);
    try {
      const raw = await fn();
      const parsed = parseState(raw);
      if (parsed) setInfo(parsed);
      useToastStore.getState().show('info', okMsg);
    } catch (e) {
      const msg = e instanceof Error ? e.message : String(e);
      useToastStore.getState().show('warning', msg);
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="space-y-3 rounded-lg border border-border bg-muted/30 p-3 text-xs">
      <div className="space-y-1.5">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 font-semibold text-foreground">
            <Wifi className="h-3.5 w-3.5 text-muted-foreground" />
            <span>지정 Wi-Fi</span>
          </div>
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              disabled={busy}
              onClick={() => void runAction(tauriBridge.pinCurrentWifi, '현재 Wi-Fi를 지정했습니다')}
              className="rounded border border-border bg-background px-2 py-1 text-[0.72rem] font-medium text-foreground hover:bg-accent disabled:opacity-50"
            >
              현재 지정
            </button>
            {info?.pinnedWifiConfigured && (
              <button
                type="button"
                disabled={busy}
                onClick={() => void runAction(tauriBridge.clearPinnedWifi, 'Wi-Fi 지정을 해제했습니다')}
                className="rounded border border-border bg-background px-2 py-1 text-[0.72rem] text-muted-foreground hover:bg-accent disabled:opacity-50"
              >
                해제
              </button>
            )}
          </div>
        </div>
        <div className="text-[0.72rem] text-muted-foreground">
          {info?.pinnedWifiConfigured
            ? `저장됨: ${info.pinnedWifiLabel}`
            : '미지정 (PC와 같은 서브넷 Wi-Fi 자동 매칭)'}
          {info?.currentWifiConnected ? ` · 현재: ${info.currentWifiLabel}` : ' · 현재 Wi-Fi 꺼짐'}
        </div>
      </div>

      <div className="border-t border-border/60" />

      <div className="space-y-1.5">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 font-semibold text-foreground">
            <Headphones className="h-3.5 w-3.5 text-muted-foreground" />
            <span>지정 이어폰</span>
          </div>
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              disabled={busy}
              onClick={() => void runAction(tauriBridge.pinCurrentEarphone, '현재 이어폰을 지정했습니다')}
              className="rounded border border-border bg-background px-2 py-1 text-[0.72rem] font-medium text-foreground hover:bg-accent disabled:opacity-50"
            >
              현재 지정
            </button>
            {info?.pinnedEarphoneName && (
              <button
                type="button"
                disabled={busy}
                onClick={() => void runAction(tauriBridge.clearPinnedEarphone, '이어폰 지정을 해제했습니다')}
                className="rounded border border-border bg-background px-2 py-1 text-[0.72rem] text-muted-foreground hover:bg-accent disabled:opacity-50"
              >
                해제
              </button>
            )}
          </div>
        </div>
        <div className="text-[0.72rem] text-muted-foreground">
          {info?.pinnedEarphoneName
            ? `저장됨: ${info.pinnedEarphoneName}`
            : '미지정 (모든 블루투스·유선 이어폰)'}
          {info?.currentEarphoneName ? ` · 현재: ${info.currentEarphoneName}` : ' · 연결된 이어폰 없음'}
        </div>
      </div>

      <div className="border-t border-border/60" />

      <div className="flex items-start justify-between gap-2">
        <div className="min-w-0 space-y-0.5 text-[0.7rem] text-muted-foreground">
          <div className="font-medium text-foreground">
            상태: {info ? info.statusText : '확인 중…'}
            {info?.targetPcIp ? ` (${info.targetPcIp})` : ''}
          </div>
          {info && (
            <div>
              Wi-Fi {info.wifiMatched ? 'OK' : '대기'} · 이어폰 {info.earphoneMatched ? 'OK' : '대기'}
              {info.suppressed ? ' · 수동해제됨' : ''}
            </div>
          )}
          {info?.lastEvent && <div className="truncate opacity-80">{info.lastEvent}</div>}
        </div>
        <button
          type="button"
          disabled={busy}
          onClick={() => void runAction(tauriBridge.triggerAutoConnectCheck, '자동 연결 상태를 다시 확인했습니다')}
          className="shrink-0 rounded border border-border bg-background p-1.5 text-muted-foreground hover:bg-accent hover:text-foreground disabled:opacity-50"
          title="지금 상태 재확인"
          aria-label="지금 상태 재확인"
        >
          <RefreshCw className="h-3.5 w-3.5" />
        </button>
      </div>
    </div>
  );
}
