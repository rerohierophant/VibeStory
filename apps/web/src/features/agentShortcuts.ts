import type { Schema } from '@/lib/api';
import { resolveShotReferences } from '@/lib/imageSource';
import type { Character, Project, SceneAsset, Shot } from '@/lib/types';

export const compactCommand = '/compact';

type Shortcut = { text: string; path?: string; keywords?: string };
export type ShortcutGroup = { label: string; options: Shortcut[] };

type Context = {
  projectId?: string;
  episodeId?: string;
  projects: Project[];
  shots: Shot[];
  characters: Character[];
  scenes: SceneAsset[];
  projectCreative?: Schema['CreativeProject'];
  episodeCreative?: Schema['CreativeEpisode'];
  canCompact: boolean;
};

const turnActive = (turn?: Schema['CreativeTurn']) => turn?.state === 'QUEUED' || turn?.state === 'RUNNING';
const mediaAvailable = (state?: string) => !['queued', 'running', 'unknown'].includes(state ?? '');
const hasFrame = (shot: Shot) => shot.images.some(image => image.id === shot.selectedImageId);

export function agentShortcuts(context: Context, search: string): ShortcutGroup[] {
  const { projectId, episodeId, projects, characters, scenes, projectCreative, episodeCreative, canCompact } = context;
  const project = projects.find(item => item.id === projectId && !item.teamId);
  const episode = project?.episodes.find(item => item.id === episodeId);
  const groups: ShortcutGroup[] = [];
  const group = (label: string, options: Shortcut[]) => groups.push({ label, options });

  if (canCompact) group('会话', [{ text: compactCommand, keywords: '压缩对话上下文' }]);

  if (!projectId || project) {
    const destinations = (project ? [project] : projects.filter(item => !item.teamId)).flatMap(item =>
      item.episodes.filter(target => target.id !== episodeId).map(target => ({
        text: project ? `打开第 ${target.index} 集 · ${target.title}` : `打开《${item.name}》第 ${target.index} 集 · ${target.title}`,
        path: `/projects/${item.id}/episodes/${target.id}/story`,
      })));
    if (destinations.length) group('打开分集', destinations);
  }

  if (!projectId) group('开始创作', [{ text: '帮我做个悬疑主题的短剧' }]);

  if (project && !episodeId) {
    const nextIndex = Math.max(0, ...project.episodes.map(item => item.index)) + 1;
    group('项目与分集', [
      { text: `新建一集叫《第 ${nextIndex} 集》` },
      ...(project.styleEditable && project.visualType !== 'realistic' ? [{ text: '把项目风格改为写实' }] : []),
    ]);
    if (projectCreative) {
      const { source, plan } = projectCreative;
      if (!source && project.episodes.length === 0) group('故事与分集', [{ text: '帮我做个悬疑主题的短剧' }]);
      if (source && !turnActive(plan) && !(plan?.current && plan.state === 'APPLIED')) {
        group('故事与分集', [{ text: plan?.current && plan.state === 'READY' ? '审阅分集草案' : '规划项目分集' }]);
      }
    }
  }

  if (episode) {
    const shots = context.shots.filter(shot => shot.projectId === projectId && shot.episodeId === episodeId)
      .sort((left, right) => left.seq - right.seq);
    const story = episode.story.trim();
    const storyOptions: Shortcut[] = [];
    if (story.length >= 20 && !shots.length && episode.breakdown !== 'running' && episode.breakdownTask?.state !== 'unknown') {
      storyOptions.push({ text: '拆成镜头给我看看' });
    }
    if (episodeCreative && story.length >= 20 && episode.story.length <= 32000 && !turnActive(episodeCreative.script)) {
      storyOptions.push({ text: '整理本集剧本' });
    }
    const script = episodeCreative?.script;
    if (script?.current && ['READY', 'APPLIED'].includes(script.state ?? '') && !turnActive(episodeCreative?.storyboard)) {
      storyOptions.push({ text: '规划本集分镜' });
    }
    group('故事与拆镜', storyOptions);
    const unconfirmed = shots.filter(shot => shot.status === 'draft' && hasFrame(shot));
    group('镜头编辑与确认', [
      ...shots.map(shot => ({ text: `把第 ${shot.seq} 镜改成${shot.shotSize === '近景' ? '特写' : '近景'}${shot.dialogue.trim() ? '，台词短一点' : ''}` })),
      ...unconfirmed.map(shot => ({ text: `确认第 ${shot.seq} 镜` })),
      ...(unconfirmed.length > 1 ? [{ text: '确认全部镜头' }] : []),
    ]);

    const images = shots.filter(shot => mediaAvailable(shot.imageState)
      && resolveShotReferences(shot, characters, scenes).every(reference => reference.version));
    const videos = shots.filter(shot => shot.status === 'confirmed' && hasFrame(shot) && mediaAvailable(shot.video.state));
    group('分镜图与视频', [
      ...(images.some(shot => !shot.images.length) ? [{ text: '给没图的镜头出图' }] : []),
      ...images.map(shot => ({ text: `给第 ${shot.seq} 镜生成分镜图` })),
      ...videos.map(shot => ({ text: `给第 ${shot.seq} 镜生成视频` })),
      ...(videos.some(shot => !shot.video.ready && shot.video.state !== 'failed')
        ? [{ text: '给本集已选首帧且缺视频的镜头生成视频' }] : []),
    ]);
    group('进度与来源', [
      ...(shots.some(shot => shot.video.ready) ? [{ text: '查看视频' }] : []),
      ...shots.filter(shot => shot.video.basedOn || shot.video.pendingBasedOn)
        .map(shot => ({ text: `第 ${shot.seq} 镜视频用了哪张首帧` })),
      ...(shots.some(shot => ['failed', 'unknown'].includes(shot.imageState) || ['failed', 'unknown'].includes(shot.video.state))
        ? [{ text: '哪些镜头没成功' }] : []),
    ]);
  }

  if (project && (!episodeId || episode)) {
    const assetOptions = (assets: (Character | SceneAsset)[], kind: string) => {
      const scoped = assets.filter(asset => asset.projectId === projectId);
      return scoped.filter(asset => !/[》\r\n]/.test(asset.name) && mediaAvailable(asset.generationState)
        && scoped.filter(other => other.name === asset.name).length === 1)
        .map(asset => ({ text: `给${kind}《${asset.name}》生成一版参考图` }));
    };
    group('参考素材', [...assetOptions(characters, '角色'), ...assetOptions(scenes, '场景')]);
  }

  const term = search.trim().toLowerCase();
  return groups.flatMap(({ label, options }) => {
    const matches = options.filter(option => label.includes(term) || option.text.toLowerCase().includes(term)
      || option.keywords?.includes(term));
    return matches.length ? [{ label, options: matches }] : [];
  });
}
