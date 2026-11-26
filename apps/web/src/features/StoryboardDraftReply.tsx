import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Button } from '@/components/Button';
import { api, type Schema } from '@/lib/api';
import { useCreativeAction } from './CreativePanels';

export function StoryboardDraftReply({ userId, projectId, episodeId, draftId, open, busy, matchingScope, onOpen }: {
  userId: string; projectId: string; episodeId: string; draftId: string; open: boolean; busy: boolean; matchingScope: boolean;
  onOpen: (project: string, episode: string, tab: 'storyboard') => void;
}) {
  const [reviewing, setReviewing] = useState(false);
  const base = `/api/episodes/${episodeId}/creative`;
  const key = ['creative-episode', userId, episodeId];
  const action = useCreativeAction(key);
  const state = useQuery({
    queryKey: key, enabled: open,
    queryFn: ({ signal }) => api<Schema['CreativeEpisode']>(base, 'GET', undefined, signal),
    refetchInterval: query => open && ['QUEUED', 'RUNNING'].includes(query.state.data?.storyboard?.state ?? '') ? 1500 : false,
  });
  const current = state.data?.storyboard;
  const matches = current?.id === draftId;
  const ready = matches && current.current && current.state === 'READY';
  const applied = matches && current.state === 'APPLIED';
  const preview = useQuery({
    queryKey: [...key, 'storyboard', draftId], enabled: open && !!ready && reviewing,
    queryFn: ({ signal }) => api<Schema['CreativeStoryboard']>(`${base}/storyboard/${draftId}`, 'GET', undefined, signal),
  });
  const draft = preview.data;
  const count = draft?.shots?.length ?? 0;
  const status = state.isError ? '暂时无法读取分镜进度。'
    : !state.data ? '正在读取分镜进度…'
    : !matches ? '已有更新的分镜草案。'
    : applied ? '分镜已应用。'
    : !current.current ? '正文或镜头已变化，请重新规划。'
    : ready ? '分镜草案已就绪，待审阅。'
    : current.state === 'FAILED' || current.state === 'UNKNOWN' ? current.error ?? '分镜规划未完成。'
    : '正在规划分镜…';
  return <section aria-label="分镜调整草案" className="space-y-2 rounded-panel border border-stroke/25 p-3 text-sm leading-6">
    <p role="status">{status}</p>
    {ready && <details onToggle={event => setReviewing(event.currentTarget.open)}>
      <summary className="w-fit cursor-pointer text-accent-soft hover:text-fg">审阅分镜草案</summary>
      <div className="mt-2 space-y-3">
        {preview.isPending && reviewing && <p className="text-xs text-muted">正在读取草案…</p>}
        {draft && <>
          <p className="font-medium">{draft.originalShotCount ? `${draft.originalShotCount} 镜 → ${count} 镜` : `${count} 个分镜`}</p>
          <ol className="max-h-80 space-y-3 overflow-auto scroll-thin">
            {draft.shots?.map((shot, index) => <li key={index} className="space-y-1 border-b border-stroke/20 pb-2">
              <p className="text-xs text-muted">第 {index + 1} 镜 · {shot.sceneName} · {shot.shotSize} · {shot.cameraMove}</p>
              <p className="whitespace-pre-wrap wrap-anywhere">{shot.description}</p>
              {shot.dialogue && <p className="whitespace-pre-wrap text-muted">台词：{shot.dialogue}</p>}
            </li>)}
          </ol>
          {draft.replacesMedia && <p className="text-xs text-warning">替换后会移除原分镜的图片和视频，并取消其生成任务。</p>}
          <Button size="sm" disabled={busy || action.isPending || !matchingScope}
            onClick={() => action.mutate({ path: `${base}/storyboard/${draftId}/apply` })}>
            {draft.originalShotCount ? `确认替换为 ${count} 镜` : `应用 ${count} 镜`}
          </Button>
        </>}
        {(action.error ?? preview.error) && <p role="alert" className="text-xs text-error-soft">{(action.error ?? preview.error)?.message}</p>}
      </div>
    </details>}
    {applied && <Button size="sm" variant="outline" onClick={() => onOpen(projectId, episodeId, 'storyboard')}>查看分镜</Button>}
    {!matchingScope && <Button size="sm" variant="outline" onClick={() => onOpen(projectId, episodeId, 'storyboard')}>打开对应分集</Button>}
  </section>;
}
