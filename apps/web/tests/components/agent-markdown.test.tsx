import { render, screen, within } from '@testing-library/react';
import { expect, it } from 'vitest';
import { AgentMarkdown } from '@/features/AgentMarkdown';

it('renders formatting while the response grows and after it is saved', () => {
  const { rerender } = render(<AgentMarkdown streaming text="**剧本已保存**" />);
  const partial = screen.getByTestId('agent-streaming-reply');
  expect(within(partial).getByText('剧本已保存', { selector: 'strong' })).toBeVisible();

  const text = '**剧本已保存**\n\n1. 打开分镜\n2. 检查镜头\n\n- 保留首帧';
  rerender(<AgentMarkdown status text={text} />);
  const saved = screen.getByRole('status');
  expect(within(saved).getByText('剧本已保存', { selector: 'strong' })).toBeVisible();
  expect(within(saved).getByText('打开分镜', { selector: 'ol li' })).toBeVisible();
  expect(within(saved).getByText('保留首帧', { selector: 'ul li' })).toBeVisible();
});
