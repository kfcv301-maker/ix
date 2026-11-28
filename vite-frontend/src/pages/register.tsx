import { Button } from '@heroui/button';
import { Input } from '@heroui/input';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { Link, Navigate } from 'react-router-dom';
import { getRegistrationStatus, registerAccount, requestRegistrationCode } from '@/api/commerce';
import { siteConfig } from '@/config/site';
import { isLoggedIn } from '@/utils/auth';
import '@/styles/login.css';

const field = {
  labelPlacement: 'outside' as const,
  variant: 'bordered' as const,
  classNames: { base: 'login-field', inputWrapper: 'login-input-wrap', input: 'login-input', label: 'login-label' },
};

export default function RegisterPage() {
  const [available, setAvailable] = useState<boolean | null>(null);
  const [email, setEmail] = useState('');
  const [code, setCode] = useState('');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [sentEmail, setSentEmail] = useState('');
  const [cooldown, setCooldown] = useState(0);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState<'code' | 'complete' | null>(null);
  const [registered, setRegistered] = useState(false);
  const submitting = useRef(false);
  const normalizedEmail = email.trim();

  useEffect(() => {
    let active = true;
    void getRegistrationStatus().then(result => {
      if (active) setAvailable(result.code === 0 && result.data?.enabled === true);
    });
    return () => { active = false; };
  }, []);

  useEffect(() => {
    if (cooldown <= 0) return;
    const timer = window.setTimeout(() => setCooldown(current => current - 1), 1000);
    return () => window.clearTimeout(timer);
  }, [cooldown]);

  async function sendCode() {
    if (submitting.current || cooldown > 0) return;
    if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(normalizedEmail)) {
      setError('请输入有效的邮箱地址。');
      return;
    }
    submitting.current = true;
    setBusy('code');
    setError('');
    setMessage('');
    try {
      const reply = await requestRegistrationCode(normalizedEmail);
      if (reply.code !== 0) {
        setError(reply.msg || '暂时无法发送，请稍后重试。');
        return;
      }
      setSentEmail(normalizedEmail);
      setCooldown(60);
      setMessage('请查收验证码邮件，也可以查看垃圾邮件文件夹。');
    } finally {
      submitting.current = false;
      setBusy(null);
    }
  }

  async function complete(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submitting.current || sentEmail !== normalizedEmail) return;
    if (!/^\d{6}$/.test(code.trim()) || !/^[A-Za-z0-9._-]{3,32}$/.test(username.trim())) {
      setError('请填写 6 位验证码。用户名需为 3–32 位字母、数字、点、下划线或连字符。');
      return;
    }
    submitting.current = true;
    setBusy('complete');
    setError('');
    try {
      const reply = await registerAccount({ email: normalizedEmail, username: username.trim(), code: code.trim(), password });
      if (reply.code !== 0) {
        setError(reply.msg || '暂时无法创建账号，请稍后重试。');
        return;
      }
      setPassword('');
      setCode('');
      setRegistered(true);
    } finally {
      submitting.current = false;
      setBusy(null);
    }
  }

  if (isLoggedIn()) return <Navigate to="/dashboard" replace />;
  return (
    <div className="login-page">
      <main className="login-stage">
        <div className="login-stack">
          <div className="login-brand"><h1>{siteConfig.name}</h1></div>
          <section className="login-form-panel" aria-labelledby="registration-heading">
            <div className="login-form-content">
              <div className="login-form-heading"><h2 id="registration-heading">注册账号</h2></div>
              {registered ? (
                <p role="status">账号已创建。请使用刚设置的用户名和密码登录。</p>
              ) : available === null ? (
                <p role="status">正在检查注册服务…</p>
              ) : !available ? (
                <p role="status">自助注册暂未开放。</p>
              ) : (
                <form className="login-form" aria-busy={busy !== null} onSubmit={complete}>
                  <Input {...field} type="email" autoComplete="email" name="email" label="邮箱"
                    maxLength={254} value={email} isDisabled={busy !== null} isRequired
                    onValueChange={value => { setEmail(value); setCode(''); setMessage(''); setError(''); }} />
                  <div className="flex items-end gap-2">
                    <Input {...field} inputMode="numeric" autoComplete="one-time-code" name="code" label="验证码"
                      maxLength={6} value={code} onValueChange={setCode} isDisabled={busy !== null} isRequired />
                    <Button type="button" variant="bordered" isLoading={busy === 'code'}
                      isDisabled={busy !== null || cooldown > 0} onPress={() => void sendCode()}>
                      {cooldown > 0 ? `${cooldown} 秒后重发` : '发送验证码'}
                    </Button>
                  </div>
                  <Input {...field} autoComplete="username" name="username" label="用户名"
                    maxLength={32} value={username} onValueChange={setUsername} isDisabled={busy !== null} isRequired />
                  <Input {...field} type="password" autoComplete="new-password" name="password" label="密码"
                    minLength={12} maxLength={512} description="至少 12 个字符"
                    value={password} onValueChange={setPassword} isDisabled={busy !== null} isRequired />
                  {message && <p className="text-sm text-default-600" role="status">{message}</p>}
                  {error && <p className="text-sm text-danger" role="alert">{error}</p>}
                  <Button className="login-submit" color="primary" type="submit" isLoading={busy === 'complete'}
                    isDisabled={busy !== null || !sentEmail || sentEmail !== normalizedEmail}>
                    创建账号
                  </Button>
                </form>
              )}
              <Link className="mt-4 inline-block text-sm text-primary" to="/">返回登录</Link>
            </div>
          </section>
        </div>
      </main>
    </div>
  );
}
