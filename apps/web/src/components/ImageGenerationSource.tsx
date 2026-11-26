import type { AssetVersionSnapshot, ShotImage } from '@/lib/types';

function VersionSource({ source, guidance }: { source: AssetVersionSnapshot; guidance?: ShotImage['guidance'] }) {
  const usage = !guidance ? '未记录图片使用情况'
    : source.versionId && guidance.usedVersionIds.includes(source.versionId) ? '采用图片参考' : '未采用图片参考';
  return (
    <span title={source.versionId}>
      {source.name} · {source.versionLabel ?? source.versionId ?? '未关联资产版本'}
      <span className="ml-2 text-muted/70">{usage}</span>
    </span>
  );
}

/** Only use this candidate's frozen receipt, never the currently selected asset versions. */
export function ImageReferenceSummary({ image }: { image: ShotImage }) {
  if (!image.inputSnapshot || !image.guidance || !['partial', 'text-only'].includes(image.guidance.mode)) return null;
  const sources = [...image.inputSnapshot.characters, image.inputSnapshot.scene].filter(source => source.name);
  const used = sources.filter(source => source.versionId && image.guidance!.usedVersionIds.includes(source.versionId));
  const omitted = sources.filter(source => !source.versionId || !image.guidance!.usedVersionIds.includes(source.versionId));
  return <p className="text-[11px] leading-5 text-muted" aria-label="本图参考使用情况">
    本图图片参考：{used.map(source => source.name).join('、') || '无'}
    {omitted.length > 0 && <>；未采用图片：{omitted.map(source => source.name).join('、')}</>}
  </p>;
}

/** 只展示这张图的历史来源，不与资产当前版本比较。 */
export function ImageGenerationSource({ image }: { image: ShotImage }) {
  const snapshot = image.inputSnapshot;

  return (
    <section aria-label="分镜生成来源" className="space-y-2 text-xs text-muted">
      <h3 className="font-medium text-fg/90">生成来源 · {image.label}</h3>
      {image.guidance?.notice && <p className="text-[11px] leading-5">{image.guidance.notice}</p>}
      {snapshot ? (
        <dl className="space-y-2 text-[11px] leading-5">
          <div className="flex items-start gap-3">
            <dt className="shrink-0 text-muted/70">人物</dt>
            <dd className="min-w-0 space-y-1 break-words">
              {snapshot.characters.length > 0
                ? snapshot.characters.map((source, index) => (
                    <div key={source.assetId ?? `${source.name}-${index}`}>
                      <VersionSource source={source} guidance={image.guidance} />
                    </div>
                  ))
                : '未引用人物资产'}
            </dd>
          </div>
          <div className="flex items-start gap-3">
            <dt className="shrink-0 text-muted/70">场景</dt>
            <dd className="min-w-0 break-words">
              <VersionSource source={snapshot.scene} guidance={image.guidance} />
            </dd>
          </div>
        </dl>
      ) : (
        <p className="text-[11px] leading-5 text-muted/70">这张分镜图未记录生成来源。</p>
      )}
    </section>
  );
}
