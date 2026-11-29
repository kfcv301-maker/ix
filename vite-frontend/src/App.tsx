import { Navigate, Route, Routes, useNavigate, useLocation } from "react-router-dom";
import { lazy, Suspense, useEffect } from "react";

import IndexPage from "@/pages/index";

import AdminLayout from "@/layouts/admin";
import { PageErrorBoundary } from "@/components/page-error-boundary";

import { isAdmin, isLoggedIn, isSelfRegisteredCustomer } from "@/utils/auth";
import { siteConfig } from "@/config/site";

const VpsPage = lazy(() => import("@/pages/vps"));
const ChangePasswordPage = lazy(() => import("@/pages/change-password"));
const DashboardPage = lazy(() => import("@/pages/dashboard"));
const ForwardPage = lazy(() => import("@/pages/forward"));
const TunnelPage = lazy(() => import("@/pages/tunnel"));
const NodePage = lazy(() => import("@/pages/node"));
const TrafficPoolsPage = lazy(() => import("@/pages/traffic-pools"));
const ManagedTrafficPoolPage = lazy(() => import("@/pages/managed-traffic-pool"));
const UserPage = lazy(() => import("@/pages/user"));
const ProfilePage = lazy(() => import("@/pages/profile"));
const LimitPage = lazy(() => import("@/pages/limit"));
const ConfigPage = lazy(() => import("@/pages/config"));
const RegisterPage = lazy(() => import("@/pages/register"));
const ShopPage = lazy(() => import("@/pages/shop"));
const ShopAdminPage = lazy(() => import("@/pages/shop-admin"));
const ShopAdminOrdersPage = lazy(() => import("@/pages/shop-admin-orders"));
const ShopPaymentSettingsPage = lazy(() => import("@/pages/shop-payment-settings"));
const SettingsPage = lazy(() => import("@/pages/settings").then((module) => ({ default: module.SettingsPage })));

const PageFallback = () => (
  <div className="flex min-h-64 items-center justify-center text-sm text-default-500">正在加载页面…</div>
);

// 简化的路由保护组件 - 使用 React Router 导航避免循环
const ProtectedRoute = ({ children, skipLayout = false, adminOnly = false }: {
  children: React.ReactNode;
  skipLayout?: boolean;
  adminOnly?: boolean;
}) => {
  const authenticated = isLoggedIn();
  const navigate = useNavigate();
  
  useEffect(() => {
    if (!authenticated) {
      // 使用 React Router 导航，避免无限跳转
      navigate('/', { replace: true });
    }
  }, [authenticated, navigate]);

  if (!authenticated) {
    return (
      <div className="flex items-center justify-center min-h-screen bg-white dark:bg-black">
        <div className="text-lg text-gray-700 dark:text-gray-200"></div>
      </div>
    );
  }

  if (adminOnly && !isAdmin()) return <Navigate to="/dashboard" replace />;

  // 如果跳过布局，直接返回子组件
  if (skipLayout) {
    return <>{children}</>;
  }

  return <AdminLayout>{children}</AdminLayout>;
};


// 登录页面路由组件 - 已登录则重定向到dashboard
const LoginRoute = () => {
  const authenticated = isLoggedIn();
  const navigate = useNavigate();
  
  useEffect(() => {
    if (authenticated) {
      // 使用 React Router 导航，避免无限跳转
      navigate('/dashboard', { replace: true });
    }
  }, [authenticated, navigate]);
  
  if (authenticated) {
    return (
      <div className="flex items-center justify-center min-h-screen bg-gray-100 dark:bg-black">
        <div className="text-lg text-gray-700 dark:text-gray-200"></div>
      </div>
    );
  }
  
  return <IndexPage />;
};

function SettingsRoute() {
  const content = <Suspense fallback={<PageFallback />}><SettingsPage /></Suspense>;
  return isLoggedIn() ? <AdminLayout>{content}</AdminLayout> : content;
}

function App() {
  const location = useLocation();
  // 立即设置页面标题（使用已从缓存读取的配置）
  useEffect(() => {
    document.title = siteConfig.name;
    
    // 异步检查是否有配置更新
    const checkTitleUpdate = async () => {
      try {
        // 引入必要的函数
        const { getCachedConfig } = await import('@/config/site');
        const cachedAppName = await getCachedConfig('app_name');
        if (cachedAppName && cachedAppName !== document.title) {
          document.title = cachedAppName;
        }
      } catch (error) {
        console.warn('检查标题更新失败:', error);
      }
    };

    // 延迟检查，避免阻塞初始渲染
    const timer = setTimeout(checkTitleUpdate, 100);

    return () => clearTimeout(timer);
  }, []);

  return (
    <PageErrorBoundary key={location.pathname}>
    <Routes>
      <Route path="/traffic-pools" element={<ProtectedRoute adminOnly><Suspense fallback={<PageFallback />}><ManagedTrafficPoolPage /></Suspense></ProtectedRoute>}/>
      <Route path="/traffic-pools/legacy" element={<ProtectedRoute adminOnly><Suspense fallback={<PageFallback />}><TrafficPoolsPage /></Suspense></ProtectedRoute>}/>
      <Route path="/" element={<LoginRoute />} />
      <Route path="/register" element={<Suspense fallback={<PageFallback />}><RegisterPage /></Suspense>} />
      <Route path="/shop" element={<ProtectedRoute><Suspense fallback={<PageFallback />}><ShopPage /></Suspense></ProtectedRoute>} />
      <Route path="/shop/orders" element={<ProtectedRoute><Suspense fallback={<PageFallback />}><ShopPage view="orders" /></Suspense></ProtectedRoute>} />
      <Route path="/shop/admin" element={<ProtectedRoute adminOnly skipLayout><Navigate to="/shop/admin/products" replace /></ProtectedRoute>} />
      <Route path="/shop/admin/products" element={<ProtectedRoute adminOnly><Suspense fallback={<PageFallback />}><ShopAdminPage /></Suspense></ProtectedRoute>} />
      <Route path="/shop/admin/orders" element={<ProtectedRoute adminOnly><Suspense fallback={<PageFallback />}><ShopAdminOrdersPage /></Suspense></ProtectedRoute>} />
      <Route path="/shop/admin/payment" element={<ProtectedRoute adminOnly><Suspense fallback={<PageFallback />}><ShopPaymentSettingsPage /></Suspense></ProtectedRoute>} />
      <Route 
        path="/change-password" 
        element={
          <ProtectedRoute skipLayout={true}>
            <Suspense fallback={<PageFallback />}><ChangePasswordPage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/dashboard" 
        element={
          <ProtectedRoute>
            <Suspense fallback={<PageFallback />}><DashboardPage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/forward" 
        element={
          <ProtectedRoute>
            <Suspense fallback={<PageFallback />}><ForwardPage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/tunnel" 
        element={
          <ProtectedRoute>
            <Suspense fallback={<PageFallback />}><TunnelPage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/node" 
        element={
          <ProtectedRoute>
            {isSelfRegisteredCustomer() ? <Navigate to="/dashboard" replace /> : <Suspense fallback={<PageFallback />}><NodePage /></Suspense>}
          </ProtectedRoute>
        } 
      />
      <Route
        path="/vps"
        element={
          <ProtectedRoute>
            {isSelfRegisteredCustomer() ? <Navigate to="/dashboard" replace /> : <Suspense fallback={<PageFallback />}><VpsPage /></Suspense>}
          </ProtectedRoute>
        }
      />
      <Route 
        path="/user" 
        element={
          <ProtectedRoute adminOnly>
            <Suspense fallback={<PageFallback />}><UserPage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/profile" 
        element={
          <ProtectedRoute>
            <Suspense fallback={<PageFallback />}><ProfilePage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/limit" 
        element={
          <ProtectedRoute adminOnly>
            <Suspense fallback={<PageFallback />}><LimitPage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/config" 
        element={
          <ProtectedRoute adminOnly>
            <Suspense fallback={<PageFallback />}><ConfigPage /></Suspense>
          </ProtectedRoute>
        } 
      />
      <Route 
        path="/settings" 
        element={<SettingsRoute />}
      />
      <Route path="*" element={<Navigate to={isLoggedIn() ? '/dashboard' : '/'} replace />} />
    </Routes>
    </PageErrorBoundary>
  );
}

export default App;
