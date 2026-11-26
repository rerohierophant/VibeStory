import type { Schema } from '@/lib/api';

const labels: Record<string, string> = {
  QUEUED: '等待执行', RUNNING: '执行中', WAITING: '等待专业任务', DONE: '已完成', FAILED: '失败', UNKNOWN: '结果未知',
};
const toolLabels: Record<string, string> = {
  load_skill: '加载创作规范', get_status: '读取项目进度', execute_action: '执行工作台操作',
  start_project_idea: '保存故事想法并提交分集规划',
  read_episode_story: '读取分集正文', rename_episode: '修改集名', create_empty_episode: '新增空白分集',
  continue_episode: '续写分集', episode_script: '处理剧本',
  delegate_child: '派发专业任务', await_child: '接收专业任务结果', read_input: '读取创作输入',
  read_previous: '读取上一版', submit_draft: '校验并保存草案',
  read_tool_result: '读取已保存结果', read_history: '回查完整记录',
  get_image_context: '读取图片与创作经验', generate_image: '按要求生成图片', evaluate_image: '记录结果评价',
  generate_asset_references: '批量提交人物与场景参考图',
  read_selected_storyboard_images: '读取本集选中分镜图',
  remember_image_preference: '保存创作偏好', save_image_recipe: '沉淀创作配方',
};

export function ExecutionRecord({ execution, activeTool, replying }: {
  execution?: Schema['Execution']; activeTool?: string; replying?: boolean;
}) {
  if (!execution) return null;
  const state = execution.state ?? '';
  const running = ['QUEUED', 'RUNNING', 'WAITING'].includes(state);
  const trace = execution.trace ?? [];
  const visible = trace.slice(running ? -3 : 0);
  const current = activeTool ? toolLabels[activeTool] ?? '处理创作任务'
    : state === 'RUNNING' && !replying ? '正在处理请求' : undefined;
  const steps = <ol className="mt-2 space-y-1.5 border-s border-stroke/25 ps-3">
    {visible.map(step => <li key={step.id} className="flex items-start gap-2">
      <span aria-hidden="true" className={step.ok ? 'text-success-soft' : 'text-error-soft'}>{step.ok ? '✓' : '!'}</span>
      <span>{toolLabels[step.tool ?? ''] ?? '处理创作任务'} · {step.ok ? '完成' : '需修正'}{step.message ? ` · ${step.message}` : ''}</span>
    </li>)}
    {current && <li className="flex items-center gap-2 text-fg">
      <span aria-hidden="true" className="size-2 shrink-0 rounded-full bg-accent motion-safe:animate-pulse" />{current}
    </li>}
  </ol>;

  if (running) return <section aria-label="创作执行记录"
    className="mb-3 rounded-card border border-stroke/25 bg-panel-2/30 px-3 py-2 text-xs leading-5 text-muted">
    <p aria-live="polite" className="font-medium text-fg">{replying ? '正在回复' : labels[state]}</p>
    {(visible.length > 0 || current) && steps}
  </section>;

  if (!trace.length && state === 'DONE') return null;
  return <details className="mb-2 text-xs leading-5 text-muted" aria-label="创作执行记录">
    <summary className="cursor-pointer hover:text-fg">执行记录 · {labels[state] ?? state} · {execution.toolCount ?? 0} 步</summary>
    {steps}
    {!!execution.context?.compactions && <p className="mt-2">已整理上下文 {execution.context.compactions} 次</p>}
  </details>;
}
