import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { ImageGenerationSource, ImageReferenceSummary } from '@/components/ImageGenerationSource';
import type { ShotImage } from '@/lib/types';

const image: ShotImage = {
  id: '1', label: '候选 1', seed: '1', createdAt: 0,
  inputSnapshot: {
    characters: [{ name: '林夕', versionId: '79', versionLabel: '旧定妆' }, { name: '沈遇', versionId: '83' }],
    scene: { name: '教学楼廊下', versionId: '81' },
  },
  guidance: { mode: 'partial', usedVersionIds: ['79'] },
};

describe('image reference receipts', () => {
  it('distinguishes the actual image input from recorded sources', () => {
    render(<><ImageReferenceSummary image={image} /><ImageGenerationSource image={image} /></>);
    expect(screen.getByLabelText('本图参考使用情况')).toHaveTextContent('本图图片参考：林夕；未采用图片：沈遇、教学楼廊下');
    expect(screen.getByText('采用图片参考').parentElement).toHaveTextContent('林夕 · 旧定妆');
    expect(screen.getAllByText('未采用图片参考')).toHaveLength(2);
  });

  it('does not infer reference use for legacy images', () => {
    const legacy = { ...image, guidance: undefined };
    render(<><ImageReferenceSummary image={legacy} /><ImageGenerationSource image={legacy} /></>);
    expect(screen.queryByLabelText('本图参考使用情况')).not.toBeInTheDocument();
    expect(screen.getAllByText('未记录图片使用情况')).toHaveLength(3);
    expect(screen.queryByText('采用图片参考')).not.toBeInTheDocument();
  });

  it('shows no image inputs when the task used text only', () => {
    render(<ImageReferenceSummary image={{ ...image, guidance: { mode: 'text-only', usedVersionIds: [] } }} />);
    expect(screen.getByLabelText('本图参考使用情况')).toHaveTextContent('本图图片参考：无；未采用图片：林夕、沈遇、教学楼廊下');
  });
});
