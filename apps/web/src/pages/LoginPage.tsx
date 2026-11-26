import { useEffect, useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { useStore } from '@/lib/store';
import { Button } from '@/components/Button';
import { Logo } from '@/components/Logo';

export function LoginPage() {
  const { login, register, user, mode } = useStore();
  const navigate = useNavigate();
  const [email, setEmail] = useState(mode === 'demo' ? 'creator@vibestory.dev' : '');
  const [password, setPassword] = useState(mode === 'demo' ? 'demo1234' : '');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [creatingAccount, setCreatingAccount] = useState(false);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const registering = creatingAccount && !!register;

  useEffect(() => {
    if (user) navigate('/', { replace: true });
  }, [user, navigate]);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (loading) return;
    const address = email.trim();
    if (!address.includes('@')) {
      setError('请输入有效邮箱');
      return;
    }
    if (password.length < 6 || !password.trim()) {
      setError('密码至少 6 位');
      return;
    }
    if (new TextEncoder().encode(password).length > 72) {
      setError('密码不可超过 72 UTF-8 字节');
      return;
    }
    if (registering && password !== confirmPassword) {
      setError('两次输入的密码不一致');
      return;
    }
    setError('');
    setLoading(true);
    try {
      if (registering) await register(address, password);
      else await login(address, password);
      navigate('/', { replace: true });
    } catch (cause) { setError(cause instanceof Error ? cause.message : registering ? '注册失败' : '登录失败'); }
    finally { setLoading(false); }
  };

  return (
    <div className="grid min-h-full grid-cols-1 lg:grid-cols-[1fr_519px]">
      <section className="relative hidden overflow-hidden lg:block">
        <div className="absolute inset-0 bg-[radial-gradient(circle_at_28%_32%,rgba(123,87,224,0.35),transparent_55%),radial-gradient(circle_at_70%_75%,rgba(217,70,239,0.22),transparent_55%)]" />
        <div
          className="absolute inset-0 opacity-[0.07]"
          style={{
            backgroundImage:
              'linear-gradient(rgba(255,255,255,.6) 1px, transparent 1px), linear-gradient(90deg, rgba(255,255,255,.6) 1px, transparent 1px)',
            backgroundSize: '64px 64px',
          }}
        />
        <div className="relative flex h-full flex-col justify-between p-14">
          <Logo size={40} wordmarkClassName="text-xl tracking-[0.18em]" />

          <div className="max-w-lg">
            <h1 className="text-[42px] leading-[1.15] tracking-wide">
              和 Agent 一起，
              <br />
              把故事变成镜头。
            </h1>
            <p className="mt-6 text-[15px] leading-7 text-muted">
              从一个想法出发，和 Agent 一起写剧本、拆分镜、生成画面与视频片段。
              逐镜审阅修改，查看版本与生成来源；将满意的创作方法保存为配方，在新作品中复用。
            </p>
            <div className="mt-10 flex flex-wrap gap-2 text-xs text-muted">
              {['Agent 协作', '分镜与视频', '逐镜迭代', '版本追溯', '配方复用'].map((tag) => (
                <span key={tag} className="rounded-full border border-white/10 px-3 py-1">
                  {tag}
                </span>
              ))}
            </div>
          </div>

          <p className="text-xs text-muted/60">{mode === 'api' ? '原型工作台 · 数据持久化保存在后端' : '离线演示 · 数据保存在本机浏览器'}</p>
        </div>
      </section>

      <section className="flex items-center justify-center border-l border-stroke/15 bg-panel/60 px-8 py-12">
        <form onSubmit={submit} className="w-full max-w-[380px]">
          <div className="mb-10 lg:hidden">
            <Logo size={36} className="mb-4" wordmarkClassName="text-lg tracking-[0.18em]" />
          </div>

          <h2 className="text-2xl font-semibold">{registering ? '创建账号' : '登录工作台'}</h2>
          <p className="mt-2 text-sm text-muted">
            {mode === 'demo' ? '后端暂不可用，使用演示账号体验工作台。' : registering ? '使用邮箱注册，创建你的第一个项目。' : '使用邮箱和密码进入工作台。'}
          </p>

          <label className="mt-8 block text-xs text-muted">
            邮箱
            <input
              className="field mt-2"
              type="email"
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              autoComplete="username"
              maxLength={254}
              required
            />
          </label>

          <label className="mt-4 block text-xs text-muted">
            密码
            <input
              className="field mt-2"
              type="password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              autoComplete={registering ? 'new-password' : 'current-password'}
              required
            />
          </label>

          {registering && (
            <label className="mt-4 block text-xs text-muted">
              确认密码
              <input
                className="field mt-2"
                type="password"
                value={confirmPassword}
                onChange={(e) => setConfirmPassword(e.target.value)}
                autoComplete="new-password"
                required
              />
            </label>
          )}

          <p role="status" className="mt-3 min-h-5 text-xs text-error">{error}</p>

          <Button type="submit" size="lg" className="mt-3 w-full" disabled={loading}>
            {registering ? (loading ? '注册中…' : '注册并进入工作台') : (loading ? '登录中…' : '进入工作台')}
          </Button>

          <div className="mt-6 flex items-center gap-2 text-xs text-muted">
            {register ? <>
              <span>{registering ? '已有账号？' : '还没有账号？'}</span>
              <button type="button" className="text-fg underline underline-offset-4" disabled={loading} onClick={() => {
                setCreatingAccount(!creatingAccount);
                setPassword('');
                setConfirmPassword('');
                setError('');
              }}>{registering ? '返回登录' : '注册账号'}</button>
            </> : <span>连接后端后可注册账号</span>}
          </div>
        </form>
      </section>
    </div>
  );
}
