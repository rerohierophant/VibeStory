import type { Schema } from '@/lib/api';
import type { Character, SceneAsset } from '@/lib/types';

export const referenceLabels = { CHARACTER: '人物', SCENE: '场景', RECIPE: '创作配方' };
type ReferenceKind = keyof typeof referenceLabels;
export type ReferenceOption = { key: string; kind: ReferenceKind; name: string; detail?: string };

export function mentionAt(text: string, caret: number) {
  const search = text.slice(0, caret).match(/(?:^|\s)[@＠]([^@＠\r\n]*)$/u)?.[1];
  return search === undefined ? undefined : { search, start: caret - search.length - 1, end: caret };
}

export function referenceGroups(projectId: string | undefined, characters: Character[], scenes: SceneAsset[],
  recipes: Schema['ImageRecipe'][], selected: ReferenceOption[], search: string) {
  const assets = (kind: ReferenceKind, items: (Character | SceneAsset)[]): ReferenceOption[] =>
    items.filter(item => item.projectId === projectId).map(item => ({ key: `${kind}:${item.id}`, kind, name: item.name }));
  const options = [
    assets('CHARACTER', characters),
    assets('SCENE', scenes),
    recipes.flatMap((recipe): ReferenceOption[] => {
      const version = recipe.versions?.find(item => item.version === recipe.version);
      if (!recipe.name || !version?.id) return [];
      const target = recipe.targetType === 'SHOT' ? '分镜' : recipe.targetType ? referenceLabels[recipe.targetType] : undefined;
      return [{ key: `RECIPE:${version.id}`, kind: 'RECIPE', name: recipe.name, detail: [target, `v${version.version}`].filter(Boolean).join(' · ') }];
    }),
  ];
  if (selected.length >= 6) return [];
  const keys = new Set(selected.map(item => item.key));
  const term = search.trim().toLocaleLowerCase();
  return options.flatMap(group => {
    const matches = group.filter(option => !keys.has(option.key)
      && `${referenceLabels[option.kind]} ${option.name} ${option.detail ?? ''}`.toLocaleLowerCase().includes(term));
    return matches.length ? [{ label: referenceLabels[matches[0].kind], options: matches }] : [];
  });
}
