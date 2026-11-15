import Markdown from 'react-markdown';

export function AgentMarkdown({ text, streaming = false, status = false }: {
  text?: string; streaming?: boolean; status?: boolean;
}) {
  if (!text) return null;
  return <div role={status ? 'status' : undefined} data-testid={streaming ? 'agent-streaming-reply' : undefined}
    className="space-y-2 text-sm leading-6 text-fg [overflow-wrap:anywhere] [&_p]:whitespace-pre-line
      [&_strong]:font-semibold [&_ol]:list-decimal [&_ul]:list-disc [&_ol]:ps-5 [&_ul]:ps-5 [&_li+li]:mt-1
      [&_h1]:text-base [&_h1]:font-semibold [&_h2]:font-semibold [&_h3]:font-semibold
      [&_a]:text-accent-soft [&_a]:underline [&_code]:rounded [&_code]:bg-panel-2 [&_code]:px-1
      [&_pre]:overflow-x-auto [&_pre]:rounded-card [&_pre]:bg-panel-2 [&_pre]:p-2
      [&_blockquote]:border-s-2 [&_blockquote]:border-stroke/50 [&_blockquote]:ps-3 [&_blockquote]:text-muted">
    <Markdown skipHtml disallowedElements={['img']}>{text}</Markdown>
  </div>;
}
