import type { Schema } from '@/lib/api';

function AssetChecklist({ title, assets }: { title: string; assets: Schema['AssetDraft'][] }) {
  return (
    <div className="min-w-0 rounded-card border border-stroke/25 bg-panel-2/30 p-3">
      <h4 className="text-xs font-medium">{title} <span className="ml-1 text-muted">{assets.length}</span></h4>
      {assets.length ? (
        <ul className="mt-2 max-h-64 divide-y divide-stroke/15 overflow-auto scroll-thin">
          {assets.map((asset) => (
            <li key={asset.name} className="py-2 text-xs leading-5">
              <p className="break-words font-medium">{asset.name}</p>
              {asset.description && <p className="break-words text-muted">{asset.description}</p>}
            </li>
          ))}
        </ul>
      ) : <p className="mt-2 text-xs text-muted">这份草案没有提议{title}。</p>}
    </div>
  );
}

export function ProjectPlanPreview({ draft }: { draft: Schema['CreativePlanPreview'] }) {
  return <div className="space-y-3">
    {draft.planShots && <p className="text-xs leading-5 text-muted">
      {draft.shotsPerEpisode ? `确认后自动为每集拆解 ${draft.shotsPerEpisode} 个文字分镜。` : '确认后自动为每集拆解文字分镜。'}
      {' '}完成后可在各集分镜页编辑，图片和视频另行生成。
    </p>}
    <h4 className="text-xs font-medium">分集 <span className="ml-1 text-muted">{draft.episodes?.length ?? 0}</span></h4>
    <ol className="max-h-80 space-y-2 overflow-auto scroll-thin">
      {draft.episodes?.map((episode, index) => (
        <li key={index} className="rounded-card border border-stroke/25 bg-panel-2/20 p-3 text-xs leading-5">
          <p className="font-medium">{index + 1}. {episode.title}</p>
          <p className="mt-1 whitespace-pre-wrap break-words text-muted">{episode.summary}</p>
          <details className="mt-1 text-muted">
            <summary className="w-fit cursor-pointer hover:text-fg">{episode.story ? '审阅本集剧本' : '核对原文边界'}</summary>
            {episode.story
              ? <p className="mt-1 whitespace-pre-wrap break-words">{episode.story}</p>
              : <>
                <p className="mt-1 whitespace-pre-wrap break-words">开头　{episode.opening}</p>
                <p className="mt-1 whitespace-pre-wrap break-words">结尾　{episode.closing}</p>
              </>}
          </details>
        </li>
      ))}
    </ol>
    <div className="grid gap-2 sm:grid-cols-2">
      <AssetChecklist title="待出图角色" assets={draft.characters ?? []} />
      <AssetChecklist title="待出图场景" assets={draft.scenes ?? []} />
    </div>
  </div>;
}
