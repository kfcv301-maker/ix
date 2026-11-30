package socket

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/go-gost/x/config"
	"github.com/go-gost/x/internal/net/udp"
	"github.com/go-gost/x/internal/util/crypto"
	"github.com/go-gost/x/internal/util/mux"
	"github.com/go-gost/x/runtimeconfig"
	"github.com/go-gost/x/service"
	"github.com/gorilla/websocket"
	"github.com/shirou/gopsutil/v3/cpu"
	"github.com/shirou/gopsutil/v3/disk"
	"github.com/shirou/gopsutil/v3/host"
	"github.com/shirou/gopsutil/v3/load"
	"github.com/shirou/gopsutil/v3/mem"
	psnet "github.com/shirou/gopsutil/v3/net"
	"github.com/shirou/gopsutil/v3/process"
)

// SystemInfo 系统信息结构体
type SystemInfo struct {
	MetricsLevel       string   `json:"metrics_level,omitempty"` // summary: 轻量心跳，detail: 完整采样
	Uptime             uint64   `json:"uptime"`                  // 开机时间	（秒）
	BytesReceived      uint64   `json:"bytes_received"`          // 接收字节数
	BytesTransmitted   uint64   `json:"bytes_transmitted"`       // 发送字节数
	CPUUsage           float64  `json:"cpu_usage"`               // CPU使用率（百分比）
	MemoryUsage        float64  `json:"memory_usage"`            // 内存使用率（百分比）
	CPUCores           int      `json:"cpu_cores,omitempty"`     // CPU逻辑核心数
	MemoryTotal        uint64   `json:"memory_total,omitempty"`  // 内存总量（字节）
	DiskTotal          uint64   `json:"disk_total,omitempty"`    // 根分区总量（字节）
	MemoryUsed         *uint64  `json:"memory_used,omitempty"`
	MemoryAvailable    *uint64  `json:"memory_available,omitempty"`
	MemoryCached       *uint64  `json:"memory_cached,omitempty"`
	SwapUsed           *uint64  `json:"swap_used,omitempty"`
	SwapTotal          *uint64  `json:"swap_total,omitempty"`
	AgentRSS           *uint64  `json:"agent_rss,omitempty"`
	AgentHeapAlloc     *uint64  `json:"agent_heap_alloc,omitempty"`
	Goroutines         *uint64  `json:"goroutines,omitempty"`
	DiskUsed           *uint64  `json:"disk_used,omitempty"`
	DiskUsedPercent    *float64 `json:"disk_used_percent,omitempty"`
	Load1              *float64 `json:"load_1,omitempty"`
	TCPConnections     *uint64  `json:"tcp_connections,omitempty"`
	UDPConnections     *uint64  `json:"udp_connections,omitempty"`
	UDPQueuedBytes     *uint64  `json:"udp_queued_bytes,omitempty"`
	UDPQueueByteLimit  *uint64  `json:"udp_queue_byte_limit,omitempty"`
	UDPQueueDrops      *uint64  `json:"udp_queue_drops,omitempty"`
	MuxMetricsEnabled  *bool    `json:"mux_metrics_enabled,omitempty"`
	MuxSessionsCurrent *uint64  `json:"mux_sessions_current,omitempty"`
	MuxStreamsCurrent  *uint64  `json:"mux_streams_current,omitempty"`
	MuxSessionsCreated *uint64  `json:"mux_sessions_created,omitempty"`
	MuxSessionsClosed  *uint64  `json:"mux_sessions_closed,omitempty"`
	TCPTuningMode      *string  `json:"tcp_tuning_mode,omitempty"`
	TCPTuningMinimum   *string  `json:"tcp_tuning_minimum,omitempty"`
	TCPTuningMaximum   *string  `json:"tcp_tuning_maximum,omitempty"`
	TCPTuningCurrent   *string  `json:"tcp_tuning_current,omitempty"`
	TCPTuningReason    *string  `json:"tcp_tuning_reason,omitempty"`
}

// NetworkStats 网络统计信息
type NetworkStats struct {
	BytesReceived    uint64 `json:"bytes_received"`    // 接收字节数
	BytesTransmitted uint64 `json:"bytes_transmitted"` // 发送字节数
}

// CPUInfo CPU信息
type CPUInfo struct {
	Usage float64 `json:"usage"` // CPU使用率（百分比）
}

// MemoryInfo 内存信息
type MemoryInfo struct {
	Usage float64 `json:"usage"` // 内存使用率（百分比）
}

// ExtendedSystemInfo contains metrics that are more expensive to obtain than
// CPU and traffic counters. It is cached for a short period so a busy node is
// not forced to rescan sockets and process data on every heartbeat.
type ExtendedSystemInfo struct {
	MemoryTotal        uint64
	MemoryUsed         *uint64
	MemoryAvailable    *uint64
	MemoryCached       *uint64
	SwapUsed           *uint64
	SwapTotal          *uint64
	CPUCores           int
	DiskTotal          uint64
	DiskUsed           *uint64
	DiskUsedPercent    *float64
	Load1              *float64
	AgentRSS           *uint64
	AgentHeapAlloc     *uint64
	Goroutines         *uint64
	TCPConnections     *uint64
	UDPConnections     *uint64
	UDPQueuedBytes     *uint64
	UDPQueueByteLimit  *uint64
	UDPQueueDrops      *uint64
	MuxMetricsEnabled  *bool
	MuxSessionsCurrent *uint64
	MuxStreamsCurrent  *uint64
	MuxSessionsCreated *uint64
	MuxSessionsClosed  *uint64
	TCPTuningMode      *string
	TCPTuningMinimum   *string
	TCPTuningMaximum   *string
	TCPTuningCurrent   *string
	TCPTuningReason    *string
}

var extendedSystemInfoCache struct {
	sync.Mutex
	value       ExtendedSystemInfo
	collectedAt time.Time
}

// Scanning sockets and process memory is materially more expensive than a
// connection heartbeat. Keep the detailed data fresh enough for the node
// monitor without doing that scan every two seconds on busy hosts.
const extendedMetricInterval = 15 * time.Second

// CommandMessage 命令消息结构体
type CommandMessage struct {
	Type      string      `json:"type"`
	Data      interface{} `json:"data"`
	RequestId string      `json:"requestId,omitempty"`
}

// CommandResponse 命令响应结构体
type CommandResponse struct {
	Type      string      `json:"type"`
	Success   bool        `json:"success"`
	Message   string      `json:"message"`
	Data      interface{} `json:"data,omitempty"`
	RequestId string      `json:"requestId,omitempty"`
}

// TcpPingRequest TCP ping请求结构体
type TcpPingRequest struct {
	IP        string `json:"ip"`
	Port      int    `json:"port"`
	Count     int    `json:"count"`
	Timeout   int    `json:"timeout"` // 超时时间(毫秒)
	RequestId string `json:"requestId,omitempty"`
}

// TcpPingResponse TCP ping响应结构体
type TcpPingResponse struct {
	IP           string  `json:"ip"`
	Port         int     `json:"port"`
	Success      bool    `json:"success"`
	AverageTime  float64 `json:"averageTime"` // 平均连接时间(ms)
	PacketLoss   float64 `json:"packetLoss"`  // 连接失败率(%)
	ErrorMessage string  `json:"errorMessage,omitempty"`
	RequestId    string  `json:"requestId,omitempty"`
}

type WebSocketReporter struct {
	url                   string
	addr                  string // 保存服务器地址
	secret                string // 保存密钥
	version               string // 保存版本号
	conn                  *websocket.Conn
	reconnectTime         time.Duration
	pingInterval          time.Duration
	configInterval        time.Duration
	ctx                   context.Context
	cancel                context.CancelFunc
	connected             bool
	connecting            bool              // 新增：正在连接状态
	connMutex             sync.Mutex        // 新增：连接状态锁
	aesCrypto             *crypto.AESCrypto // 新增：AES加密器
	onConnected           func()            // WebSocket 每次连通后的轻量回调
	lastDetailedMetricsAt time.Time
	runtimeConfig         *runtimeconfig.Manager
}

// NewWebSocketReporter 创建一个新的WebSocket报告器
func NewWebSocketReporter(serverURL string, secret string) *WebSocketReporter {
	ctx, cancel := context.WithCancel(context.Background())

	// 创建 AES 加密器
	aesCrypto, err := crypto.NewAESCrypto(secret)
	if err != nil {
		fmt.Printf("❌ 创建 AES 加密器失败: %v\n", err)
		aesCrypto = nil
	} else {
		fmt.Printf("🔐 AES 加密器创建成功\n")
	}

	return &WebSocketReporter{
		url:            serverURL,
		reconnectTime:  5 * time.Second,  // 重连间隔
		pingInterval:   2 * time.Second,  // 发送间隔改为2秒
		configInterval: 10 * time.Minute, // 配置上报间隔
		ctx:            ctx,
		cancel:         cancel,
		connected:      false,
		connecting:     false,
		aesCrypto:      aesCrypto,
	}
}

// Start 启动WebSocket报告器
func (w *WebSocketReporter) Start() {
	go w.run()
}

// Stop 停止WebSocket报告器
func (w *WebSocketReporter) Stop() {
	w.cancel()
	w.connMutex.Lock()
	conn := w.conn
	w.conn, w.connected = nil, false
	w.connMutex.Unlock()
	if conn != nil {
		conn.Close()
	}
	if w.runtimeConfig != nil {
		w.runtimeConfig.Stop()
	}
}

// SetConnectedHandler registers work that must run after every successful
// WebSocket connection. The callback is deliberately invoked asynchronously:
// a slow HTTP report must never hold the WebSocket connection lock or delay
// the monitoring heartbeat.
func (w *WebSocketReporter) SetConnectedHandler(handler func()) {
	w.connMutex.Lock()
	w.onConnected = handler
	alreadyConnected := w.connected
	w.connMutex.Unlock()
	// StartWebSocketReporterWithConfig starts the reporter immediately. On a
	// very fast local/network connection it may already be connected before the
	// caller attaches its callback, so run the same recovery path once here.
	if alreadyConnected && handler != nil {
		go handler()
	}
}

// run 主运行循环
func (w *WebSocketReporter) run() {
	for {
		select {
		case <-w.ctx.Done():
			return
		default:
			// 检查连接状态，避免重复连接
			w.connMutex.Lock()
			needConnect := !w.connected && !w.connecting
			w.connMutex.Unlock()

			if needConnect {
				if err := w.connect(); err != nil {
					fmt.Printf("❌ WebSocket连接失败: %v，%v后重试\n", err, w.reconnectTime)
					select {
					case <-time.After(w.reconnectTime):
						continue
					case <-w.ctx.Done():
						return
					}
				}
			}

			// 连接成功，开始发送消息
			w.connMutex.Lock()
			isConnected := w.connected
			w.connMutex.Unlock()
			if isConnected {
				w.handleConnection()
			} else {
				// 如果连接失败，等待重试
				select {
				case <-time.After(w.reconnectTime):
					continue
				case <-w.ctx.Done():
					return
				}
			}
		}
	}
}

// connect 建立WebSocket连接
func (w *WebSocketReporter) connect() error {
	w.connMutex.Lock()
	defer w.connMutex.Unlock()
	if err := w.ctx.Err(); err != nil {
		return err
	}

	// 如果已经在连接中或已连接，直接返回
	if w.connecting || w.connected {
		return nil
	}

	// 设置连接中状态
	w.connecting = true
	defer func() {
		w.connecting = false
	}()

	// 重新读取 config.json 获取最新的协议配置
	type LocalConfig struct {
		Addr   string `json:"addr"`
		Secret string `json:"secret"`
		Http   int    `json:"http"`
		Tls    int    `json:"tls"`
		Socks  int    `json:"socks"`
	}

	var cfg LocalConfig
	if b, err := os.ReadFile("config.json"); err == nil {
		json.Unmarshal(b, &cfg)
	}

	// 使用最新配置重新构建 URL。面板地址是 https:// 时必须改用 wss://，
	// 不能再像旧版一样无条件拼接 ws://。
	currentURL, err := buildSystemInfoWebSocketURL(w.addr, w.version, cfg.Http, cfg.Tls, cfg.Socks)
	if err != nil {
		return err
	}

	u, err := url.Parse(currentURL)
	if err != nil {
		return fmt.Errorf("解析 WebSocket URL 失败: %w", err)
	}

	// Do not mutate the process-wide dialer or let a stopped reporter finish a
	// pending authenticated handshake and publish another live connection.
	dialer := *websocket.DefaultDialer
	dialer.HandshakeTimeout = 10 * time.Second
	// Gorilla's context cancels TCP dialing but an established socket can still
	// wait for HTTP upgrade headers. Close that socket when this reporter stops.
	var stopHandshakeWatch func() bool
	watchDial := func(dial func(context.Context, string, string) (net.Conn, error)) func(context.Context, string, string) (net.Conn, error) {
		return func(ctx context.Context, network, address string) (net.Conn, error) {
			conn, err := dial(ctx, network, address)
			if err == nil {
				stopHandshakeWatch = context.AfterFunc(w.ctx, func() { conn.Close() })
			}
			return conn, err
		}
	}
	dialTCP := dialer.NetDialContext
	if dialTCP == nil {
		if dialer.NetDial != nil {
			dialTCP = func(_ context.Context, network, address string) (net.Conn, error) {
				return dialer.NetDial(network, address)
			}
		} else {
			dialTCP = (&net.Dialer{}).DialContext
		}
	}
	dialer.NetDialContext = watchDial(dialTCP)
	if dialer.NetDialTLSContext != nil {
		dialer.NetDialTLSContext = watchDial(dialer.NetDialTLSContext)
	}
	defer func() {
		if stopHandshakeWatch != nil {
			stopHandshakeWatch()
		}
	}()

	headers := http.Header{}
	headers.Set("Authorization", "Bearer "+w.secret)
	conn, _, err := dialer.DialContext(w.ctx, u.String(), headers)
	if err != nil {
		return fmt.Errorf("连接WebSocket失败: %v", err)
	}
	if err := w.ctx.Err(); err != nil {
		conn.Close()
		return err
	}

	// 如果在连接过程中已经有连接了，关闭新连接
	if w.conn != nil && w.connected {
		conn.Close()
		return nil
	}

	w.conn = conn
	w.connected = true
	connectedHandler := w.onConnected
	if w.runtimeConfig != nil {
		go w.runtimeConfig.Refresh()
	}

	// 设置关闭处理器来检测连接状态
	conn.SetCloseHandler(func(code int, text string) error {
		w.connMutex.Lock()
		if w.conn == conn {
			w.connected = false
		}
		w.connMutex.Unlock()
		return nil
	})

	// A panel restart does not restart the Agent, so the periodic ten-minute
	// configuration reporter used to leave a just-reconnected node waiting for
	// its next tick. Report the current inventory now so the panel can restore
	// only services that are actually missing, without an edit/save operation.
	if connectedHandler != nil {
		go connectedHandler()
	}

	fmt.Printf("✅ WebSocket连接建立成功 (http=%d, tls=%d, socks=%d)\n", cfg.Http, cfg.Tls, cfg.Socks)
	return nil
}

// buildSystemInfoWebSocketURL 同时支持以下面板地址：
// host:port（默认 ws）、http://（ws）、https://（wss）、ws://、wss://。
func buildSystemInfoWebSocketURL(addr, version string, http, tls, socks int) (string, error) {
	rawAddr := strings.TrimSpace(addr)
	if rawAddr == "" {
		return "", fmt.Errorf("面板地址为空")
	}
	if !strings.Contains(rawAddr, "://") {
		rawAddr = "ws://" + rawAddr
	}

	u, err := url.Parse(rawAddr)
	if err != nil {
		return "", fmt.Errorf("解析面板地址失败: %w", err)
	}
	if u.Host == "" {
		return "", fmt.Errorf("无效的面板地址: %s", addr)
	}

	switch strings.ToLower(u.Scheme) {
	case "http":
		u.Scheme = "ws"
	case "https":
		u.Scheme = "wss"
	case "ws", "wss":
		// 已经是 WebSocket 协议，保持不变。
	default:
		return "", fmt.Errorf("不支持的面板协议: %s", u.Scheme)
	}

	u.Path = strings.TrimRight(u.Path, "/") + "/system-info"
	query := u.Query()
	query.Set("type", "1")
	query.Set("version", version)
	query.Set("http", strconv.Itoa(http))
	query.Set("tls", strconv.Itoa(tls))
	query.Set("socks", strconv.Itoa(socks))
	u.RawQuery = query.Encode()
	return u.String(), nil
}

// handleConnection 处理WebSocket连接
func (w *WebSocketReporter) handleConnection() {
	w.connMutex.Lock()
	conn := w.conn
	w.connMutex.Unlock()
	if conn == nil {
		return
	}
	defer func() {
		conn.Close()
		w.connMutex.Lock()
		if w.conn == conn {
			w.conn, w.connected = nil, false
		}
		w.connMutex.Unlock()
		fmt.Printf("🔌 WebSocket连接已关闭\n")
	}()

	// 启动消息接收goroutine
	go w.receiveMessages(conn)

	// 主发送循环
	ticker := time.NewTicker(w.pingInterval)
	defer ticker.Stop()

	for {
		select {
		case <-w.ctx.Done():
			return
		case <-ticker.C:
			// 检查连接状态
			w.connMutex.Lock()
			isConnected := w.conn == conn && w.connected
			w.connMutex.Unlock()

			if !isConnected {
				return
			}

			// The lightweight heartbeat preserves quick offline detection and
			// real-time traffic rates. Full host/process/socket collection is
			// deliberately throttled for nodes with many connections.
			now := time.Now()
			detailed := w.lastDetailedMetricsAt.IsZero() || now.Sub(w.lastDetailedMetricsAt) >= extendedMetricInterval
			sysInfo := w.collectSystemInfo(detailed)
			if err := w.sendSystemInfo(sysInfo); err != nil {
				fmt.Printf("❌ 发送系统信息失败: %v，准备重连\n", err)
				return
			}
			if detailed {
				w.lastDetailedMetricsAt = now
			}
		}
	}
}

// collectSystemInfo 收集系统信息。摘要采样只包含看板实时所需的数据；
// detail 采样额外收集套接字、进程和磁盘等较重指标。
func (w *WebSocketReporter) collectSystemInfo(detailed bool) SystemInfo {
	networkStats := getNetworkStats()
	cpuInfo := getCPUInfo()
	memoryInfo := getMemoryInfo()

	info := SystemInfo{
		Uptime:           getUptime(),
		BytesReceived:    networkStats.BytesReceived,
		BytesTransmitted: networkStats.BytesTransmitted,
		CPUUsage:         cpuInfo.Usage,
		MemoryUsage:      memoryInfo.Usage,
		MetricsLevel:     "summary",
	}
	if !detailed {
		return info
	}

	extendedInfo := getExtendedSystemInfo()
	info.MetricsLevel = "detail"
	info.CPUCores = extendedInfo.CPUCores
	info.MemoryTotal = extendedInfo.MemoryTotal
	info.DiskTotal = extendedInfo.DiskTotal
	info.MemoryUsed = extendedInfo.MemoryUsed
	info.MemoryAvailable = extendedInfo.MemoryAvailable
	info.MemoryCached = extendedInfo.MemoryCached
	info.SwapUsed = extendedInfo.SwapUsed
	info.SwapTotal = extendedInfo.SwapTotal
	info.AgentRSS = extendedInfo.AgentRSS
	info.AgentHeapAlloc = extendedInfo.AgentHeapAlloc
	info.Goroutines = extendedInfo.Goroutines
	info.DiskUsed = extendedInfo.DiskUsed
	info.DiskUsedPercent = extendedInfo.DiskUsedPercent
	info.Load1 = extendedInfo.Load1
	info.TCPConnections = extendedInfo.TCPConnections
	info.UDPConnections = extendedInfo.UDPConnections
	info.UDPQueuedBytes = extendedInfo.UDPQueuedBytes
	info.UDPQueueByteLimit = extendedInfo.UDPQueueByteLimit
	info.UDPQueueDrops = extendedInfo.UDPQueueDrops
	info.MuxMetricsEnabled = extendedInfo.MuxMetricsEnabled
	info.MuxSessionsCurrent = extendedInfo.MuxSessionsCurrent
	info.MuxStreamsCurrent = extendedInfo.MuxStreamsCurrent
	info.MuxSessionsCreated = extendedInfo.MuxSessionsCreated
	info.MuxSessionsClosed = extendedInfo.MuxSessionsClosed
	info.TCPTuningMode = extendedInfo.TCPTuningMode
	info.TCPTuningMinimum = extendedInfo.TCPTuningMinimum
	info.TCPTuningMaximum = extendedInfo.TCPTuningMaximum
	info.TCPTuningCurrent = extendedInfo.TCPTuningCurrent
	info.TCPTuningReason = extendedInfo.TCPTuningReason
	return info
}

// sendSystemInfo 发送系统信息
func (w *WebSocketReporter) sendSystemInfo(sysInfo SystemInfo) error {
	w.connMutex.Lock()
	defer w.connMutex.Unlock()

	if w.conn == nil || !w.connected {
		return fmt.Errorf("连接未建立")
	}

	// 转换为JSON
	jsonData, err := json.Marshal(sysInfo)
	if err != nil {
		return fmt.Errorf("序列化系统信息失败: %v", err)
	}

	var messageData []byte

	// 如果有加密器，则加密数据
	if w.aesCrypto != nil {
		encryptedData, err := w.aesCrypto.Encrypt(jsonData)
		if err != nil {
			fmt.Printf("⚠️ 加密失败，发送原始数据: %v\n", err)
			messageData = jsonData
		} else {
			// 创建加密消息包装器
			encryptedMessage := map[string]interface{}{
				"encrypted": true,
				"data":      encryptedData,
				"timestamp": time.Now().Unix(),
			}
			messageData, err = json.Marshal(encryptedMessage)
			if err != nil {
				fmt.Printf("⚠️ 序列化加密消息失败，发送原始数据: %v\n", err)
				messageData = jsonData
			}
		}
	} else {
		messageData = jsonData
	}

	// 设置写入超时
	w.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))

	if err := w.conn.WriteMessage(websocket.TextMessage, messageData); err != nil {
		w.connected = false // 标记连接已断开
		return fmt.Errorf("写入消息失败: %v", err)
	}

	return nil
}

// receiveMessages 接收服务端发送的消息
func (w *WebSocketReporter) receiveMessages(conn *websocket.Conn) {
	for {
		select {
		case <-w.ctx.Done():
			return
		default:
			w.connMutex.Lock()
			connected := w.conn == conn && w.connected
			w.connMutex.Unlock()

			if conn == nil || !connected {
				return
			}

			// 设置读取超时
			conn.SetReadDeadline(time.Now().Add(30 * time.Second))

			messageType, message, err := conn.ReadMessage()
			if err != nil {
				if websocket.IsUnexpectedCloseError(err, websocket.CloseGoingAway, websocket.CloseAbnormalClosure) {
					fmt.Printf("❌ WebSocket读取消息错误: %v\n", err)
				}
				w.connMutex.Lock()
				if w.conn == conn {
					w.connected = false
				}
				w.connMutex.Unlock()
				return
			}

			// An old receiver must not consume another connection's frames or
			// process buffered commands after its connection has been replaced.
			w.connMutex.Lock()
			current := w.conn == conn && w.connected
			w.connMutex.Unlock()
			if !current {
				return
			}
			// 处理接收到的消息
			w.handleReceivedMessage(messageType, message)
		}
	}
}

// handleReceivedMessage 处理接收到的消息
func (w *WebSocketReporter) handleReceivedMessage(messageType int, message []byte) {
	switch messageType {
	case websocket.TextMessage:
		// 先检查是否是加密消息
		var encryptedWrapper struct {
			Encrypted bool   `json:"encrypted"`
			Data      string `json:"data"`
			Timestamp int64  `json:"timestamp"`
		}

		// 尝试解析为加密消息格式
		if err := json.Unmarshal(message, &encryptedWrapper); err == nil && encryptedWrapper.Encrypted {
			if w.aesCrypto != nil {
				// 解密数据
				decryptedData, err := w.aesCrypto.Decrypt(encryptedWrapper.Data)
				if err != nil {
					fmt.Printf("❌ 解密失败: %v\n", err)
					w.sendErrorResponse("DecryptError", fmt.Sprintf("解密失败: %v", err))
					return
				}
				message = decryptedData
			} else {
				fmt.Printf("❌ 收到加密消息但没有加密器\n")
				w.sendErrorResponse("NoDecryptor", "没有可用的解密器")
				return
			}
		}
		// 先尝试解析是否是压缩消息
		var compressedMsg struct {
			Type       string          `json:"type"`
			Compressed bool            `json:"compressed"`
			Data       json.RawMessage `json:"data"`
			RequestId  string          `json:"requestId,omitempty"`
		}

		if err := json.Unmarshal(message, &compressedMsg); err == nil && compressedMsg.Compressed {
			// 处理压缩消息
			fmt.Printf("📥 收到压缩消息，正在解压...\n")

			// 解压数据
			gzipReader, err := gzip.NewReader(bytes.NewReader(compressedMsg.Data))
			if err != nil {
				fmt.Printf("❌ 创建解压读取器失败: %v\n", err)
				w.sendErrorResponse("DecompressError", fmt.Sprintf("解压失败: %v", err))
				return
			}
			defer gzipReader.Close()

			var decompressedData bytes.Buffer
			if _, err := decompressedData.ReadFrom(gzipReader); err != nil {
				fmt.Printf("❌ 解压数据失败: %v\n", err)
				w.sendErrorResponse("DecompressError", fmt.Sprintf("解压失败: %v", err))
				return
			}

			// 使用解压后的数据继续处理
			message = decompressedData.Bytes()

			// 构建解压后的命令消息
			var cmdMsg CommandMessage
			cmdMsg.Type = compressedMsg.Type
			cmdMsg.RequestId = compressedMsg.RequestId
			if err := json.Unmarshal(message, &cmdMsg.Data); err != nil {
				fmt.Printf("❌ 解析解压后的命令数据失败: %v\n", err)
				w.sendErrorResponse("ParseError", fmt.Sprintf("解析命令失败: %v", err))
				return
			}

			if cmdMsg.Type != "call" {
				w.routeCommand(cmdMsg)
			}
		} else {
			// 处理普通消息
			var cmdMsg CommandMessage
			if err := json.Unmarshal(message, &cmdMsg); err != nil {
				fmt.Printf("❌ 解析命令消息失败: %v\n", err)
				w.sendErrorResponse("ParseError", fmt.Sprintf("解析命令失败: %v", err))
				return
			}
			if cmdMsg.Type != "call" {
				w.routeCommand(cmdMsg)
			}
		}

	default:
		fmt.Printf("📨 收到未知类型消息: %d\n", messageType)
	}
}

// routeCommand 路由命令到对应的处理函数
func (w *WebSocketReporter) routeCommand(cmd CommandMessage) {
	// Command payloads may contain node/provider credentials. Log metadata only.
	fmt.Println("🔔 收到命令: ", cmd.Type)
	var err error
	var response CommandResponse

	// 传递 requestId
	response.RequestId = cmd.RequestId

	switch cmd.Type {
	case "GetOutboundRoutes":
		response.Type = "GetOutboundRoutesResponse"
		response.Data, err = getOutboundRoutes(cmd.Data)
	case "NodeRuntimeConfigCapabilities":
		response.Type = "NodeRuntimeConfigCapabilitiesResponse"
		response.Data = map[string]any{"nodeRuntimeConfig": 1, "hotApply": []string{"ddns"}}
	case "SetNodeRuntimeConfig":
		response.Type = "SetNodeRuntimeConfigResponse"
		var cfg runtimeconfig.Config
		b, marshalErr := json.Marshal(cmd.Data)
		if marshalErr != nil || json.Unmarshal(b, &cfg) != nil {
			err = fmt.Errorf("invalid node runtime configuration")
		} else if w.runtimeConfig == nil {
			err = fmt.Errorf("node runtime configuration manager unavailable")
		} else {
			err = w.runtimeConfig.Apply(cfg)
			if err == nil {
				response.Data = map[string]any{"revision": cfg.Revision, "applied": []string{"ddns"}, "tcpTuningRequiresInstall": true}
			}
		}
	// Service 相关命令
	case "AddService":
		err = w.handleAddService(cmd.Data)
		response.Type = "AddServiceResponse"
	case "UpdateService":
		err = w.handleUpdateService(cmd.Data)
		response.Type = "UpdateServiceResponse"
	case "DeleteService":
		err = w.handleDeleteService(cmd.Data)
		response.Type = "DeleteServiceResponse"
	case "PauseService":
		err = w.handlePauseService(cmd.Data)
		response.Type = "PauseServiceResponse"
	case "ResumeService":
		err = w.handleResumeService(cmd.Data)
		response.Type = "ResumeServiceResponse"

	// Chain 相关命令
	case "AddChains":
		err = w.handleAddChain(cmd.Data)
		response.Type = "AddChainsResponse"
	case "UpdateChains":
		err = w.handleUpdateChain(cmd.Data)
		response.Type = "UpdateChainsResponse"
	case "DeleteChains":
		err = w.handleDeleteChain(cmd.Data)
		response.Type = "DeleteChainsResponse"

	// Limiter 相关命令
	case "AddLimiters":
		err = w.handleAddLimiter(cmd.Data)
		response.Type = "AddLimitersResponse"
	case "UpdateLimiters":
		err = w.handleUpdateLimiter(cmd.Data)
		response.Type = "UpdateLimitersResponse"
	case "DeleteLimiters":
		err = w.handleDeleteLimiter(cmd.Data)
		response.Type = "DeleteLimitersResponse"

	// TCP Ping 诊断命令
	case "TcpPing":
		var tcpPingResult TcpPingResponse
		tcpPingResult, err = w.handleTcpPing(cmd.Data)
		response.Type = "TcpPingResponse"
		response.Data = tcpPingResult

	// Protocol blocking switches
	case "SetProtocol":
		err = w.handleSetProtocol(cmd.Data)
		response.Type = "SetProtocolResponse"
	case "UserProtocolPolicyCapabilities":
		response.Type = "UserProtocolPolicyCapabilitiesResponse"
		response.Data = map[string]any{"userProtocolPolicy": 1}
	case "ForwardProxyProtocolCapabilities":
		response.Type = "ForwardProxyProtocolCapabilitiesResponse"
		response.Data = map[string]any{"forwardProxyProtocol": 2, "proxyProtocolVersions": []int{1, 2, 3}}
	case "SetUserProtocolPolicy":
		err = w.handleSetUserProtocolPolicy(cmd.Data)
		response.Type = "SetUserProtocolPolicyResponse"

	default:
		err = fmt.Errorf("未知命令类型: %s", cmd.Type)
		response.Type = "UnknownCommandResponse"
	}

	// 发送响应
	if err == nil && cmd.Type != "GetOutboundRoutes" && cmd.Type != "UserProtocolPolicyCapabilities" && cmd.Type != "ForwardProxyProtocolCapabilities" && cmd.Type != "NodeRuntimeConfigCapabilities" && cmd.Type != "SetNodeRuntimeConfig" && cmd.Type != "SetProtocol" {
		err = saveConfig()
	}
	if err != nil {
		response.Success = false
		response.Message = err.Error()
	} else {
		response.Success = true
		response.Message = "OK"
	}

	w.sendResponse(response)
}

// Service 命令处理函数
func (w *WebSocketReporter) handleAddService(data interface{}) error {
	// 将 interface{} 转换为 JSON 再解析为具体类型
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	// 预处理：将字符串格式的 duration 转换为纳秒数
	processedData, err := w.preprocessDurationFields(jsonData)
	if err != nil {
		return fmt.Errorf("预处理duration字段失败: %v", err)
	}

	var services []config.ServiceConfig
	if err := json.Unmarshal(processedData, &services); err != nil {
		return fmt.Errorf("解析服务配置失败: %v", err)
	}

	req := createServicesRequest{Data: services}
	return createServices(req)
}

func (w *WebSocketReporter) handleUpdateService(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	// 预处理：将字符串格式的 duration 转换为纳秒数
	processedData, err := w.preprocessDurationFields(jsonData)
	if err != nil {
		return fmt.Errorf("预处理duration字段失败: %v", err)
	}

	var services []config.ServiceConfig
	if err := json.Unmarshal(processedData, &services); err != nil {
		return fmt.Errorf("解析服务配置失败: %v", err)
	}

	req := updateServicesRequest{Data: services}
	return updateServices(req)
}

func (w *WebSocketReporter) handleDeleteService(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	var req deleteServicesRequest
	if err := json.Unmarshal(jsonData, &req); err != nil {
		return fmt.Errorf("解析删除请求失败: %v", err)
	}

	return deleteServices(req)
}

func (w *WebSocketReporter) handlePauseService(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	var req pauseServicesRequest
	if err := json.Unmarshal(jsonData, &req); err != nil {
		return fmt.Errorf("解析暂停请求失败: %v", err)
	}

	return pauseServices(req)
}

func (w *WebSocketReporter) handleResumeService(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	var req resumeServicesRequest
	if err := json.Unmarshal(jsonData, &req); err != nil {
		return fmt.Errorf("解析恢复请求失败: %v", err)
	}

	return resumeServices(req)
}

// Chain 命令处理函数
func (w *WebSocketReporter) handleAddChain(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	var chainConfig config.ChainConfig
	if err := json.Unmarshal(jsonData, &chainConfig); err != nil {
		return fmt.Errorf("解析链配置失败: %v", err)
	}

	req := createChainRequest{Data: chainConfig}
	return createChain(req)
}

func (w *WebSocketReporter) handleUpdateChain(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	// 对于更新操作，Java端发送的格式可能是: {"chain": "name", "data": {...}}
	var updateReq struct {
		Chain string             `json:"chain"`
		Data  config.ChainConfig `json:"data"`
	}

	// 尝试解析为更新请求格式
	if err := json.Unmarshal(jsonData, &updateReq); err != nil {
		// 如果失败，可能是直接的ChainConfig，从name字段获取chain名称
		var chainConfig config.ChainConfig
		if err := json.Unmarshal(jsonData, &chainConfig); err != nil {
			return fmt.Errorf("解析链配置失败: %v", err)
		}
		updateReq.Chain = chainConfig.Name
		updateReq.Data = chainConfig
	}

	req := updateChainRequest{
		Chain: updateReq.Chain,
		Data:  updateReq.Data,
	}
	return updateChain(req)
}

func (w *WebSocketReporter) handleDeleteChain(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	// 删除操作可能是: {"chain": "name"} 或者直接是链名称字符串
	var deleteReq deleteChainRequest

	// 尝试解析为删除请求格式
	if err := json.Unmarshal(jsonData, &deleteReq); err != nil {
		// 如果失败，可能是字符串格式的名称
		var chainName string
		if err := json.Unmarshal(jsonData, &chainName); err != nil {
			return fmt.Errorf("解析链删除请求失败: %v", err)
		}
		deleteReq.Chain = chainName
	}

	return deleteChain(deleteReq)
}

// Limiter 命令处理函数
func (w *WebSocketReporter) handleAddLimiter(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	var limiterConfig config.LimiterConfig
	if err := json.Unmarshal(jsonData, &limiterConfig); err != nil {
		return fmt.Errorf("解析限流器配置失败: %v", err)
	}

	req := createLimiterRequest{Data: limiterConfig}
	return createLimiter(req)
}

func (w *WebSocketReporter) handleUpdateLimiter(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	// 对于更新操作，Java端发送的格式可能是: {"limiter": "name", "data": {...}}
	var updateReq struct {
		Limiter string               `json:"limiter"`
		Data    config.LimiterConfig `json:"data"`
	}

	// 尝试解析为更新请求格式
	if err := json.Unmarshal(jsonData, &updateReq); err != nil {
		// 如果失败，可能是直接的LimiterConfig，从name字段获取limiter名称
		var limiterConfig config.LimiterConfig
		if err := json.Unmarshal(jsonData, &limiterConfig); err != nil {
			return fmt.Errorf("解析限流器配置失败: %v", err)
		}
		updateReq.Limiter = limiterConfig.Name
		updateReq.Data = limiterConfig
	}

	req := updateLimiterRequest{
		Limiter: updateReq.Limiter,
		Data:    updateReq.Data,
	}
	return updateLimiter(req)
}

func (w *WebSocketReporter) handleDeleteLimiter(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化数据失败: %v", err)
	}

	// 删除操作可能是: {"limiter": "name"} 或者直接是限流器名称字符串
	var deleteReq deleteLimiterRequest

	// 尝试解析为删除请求格式
	if err := json.Unmarshal(jsonData, &deleteReq); err != nil {
		// 如果失败，可能是字符串格式的名称
		var limiterName string
		if err := json.Unmarshal(jsonData, &limiterName); err != nil {
			return fmt.Errorf("解析限流器删除请求失败: %v", err)
		}
		deleteReq.Limiter = limiterName
	}

	return deleteLimiter(deleteReq)
}

// Serialize persistence and activation so concurrent commands cannot leave
// memory with an older snapshot than the one most recently saved to disk.
var protocolUpdateMu sync.Mutex

// handleSetProtocol 处理设置屏蔽协议的命令
func (w *WebSocketReporter) handleSetProtocol(data interface{}) error {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化协议设置失败: %v", err)
	}

	// 支持 {"http":0/1, "tls":0/1, "socks":0/1}
	var req struct {
		HTTP  *int `json:"http"`
		TLS   *int `json:"tls"`
		SOCKS *int `json:"socks"`
	}
	if err := json.Unmarshal(jsonData, &req); err != nil {
		return fmt.Errorf("解析协议设置失败: %v", err)
	}

	// 读取当前值作为默认
	httpVal, tlsVal, socksVal := 0, 0, 0

	if req.HTTP != nil {
		if *req.HTTP != 0 && *req.HTTP != 1 {
			return fmt.Errorf("http 取值必须为0或1")
		}
		httpVal = *req.HTTP
	}
	if req.TLS != nil {
		if *req.TLS != 0 && *req.TLS != 1 {
			return fmt.Errorf("tls 取值必须为0或1")
		}
		tlsVal = *req.TLS
	}
	if req.SOCKS != nil {
		if *req.SOCKS != 0 && *req.SOCKS != 1 {
			return fmt.Errorf("socks 取值必须为0或1")
		}
		socksVal = *req.SOCKS
	}

	protocolUpdateMu.Lock()
	defer protocolUpdateMu.Unlock()
	// Persist first. A disk failure must not change traffic after a negative ACK.
	if err := updateLocalConfigJSON(httpVal, tlsVal, socksVal); err != nil {
		return fmt.Errorf("写入config.json失败: %v", err)
	}
	// This atomic store cannot fail. Omitted fields keep the legacy zero default.
	service.SetProtocolBlock(httpVal, tlsVal, socksVal)
	return nil
}

// updateLocalConfigJSON 将 http/tls/socks 写入工作目录下的 config.json
func updateLocalConfigJSON(httpVal int, tlsVal int, socksVal int) error {
	return runtimeconfig.UpdateLocal("config.json", func(doc map[string]any) error {
		doc["http"], doc["tls"], doc["socks"] = httpVal, tlsVal, socksVal
		return nil
	})
}

// handleCall 处理服务端的call回调消息
func (w *WebSocketReporter) handleCall(data interface{}) error {
	// 解析call数据
	jsonData, err := json.Marshal(data)
	if err != nil {
		return fmt.Errorf("序列化call数据失败: %v", err)
	}

	// 可以根据call的具体内容进行不同的处理
	var callData map[string]interface{}
	if err := json.Unmarshal(jsonData, &callData); err != nil {
		return fmt.Errorf("解析call数据失败: %v", err)
	}

	fmt.Printf("🔔 收到服务端call回调: %v\n", callData)

	// 根据call的类型执行不同的操作
	if callType, exists := callData["type"]; exists {
		switch callType {
		case "ping":
			fmt.Printf("📡 收到ping，发送pong回应\n")
			// 可以在这里发送pong响应
		case "info_request":
			fmt.Printf("📊 服务端请求额外信息\n")
			// 可以在这里发送额外的系统信息
		case "command":
			fmt.Printf("⚡ 服务端发送执行命令\n")
			// 可以在这里执行特定命令
		default:
			fmt.Printf("❓ 未知的call类型: %v\n", callType)
		}
	}

	// 简单返回成功，表示call已被处理
	return nil
}

// sendResponse 发送响应消息到服务端
func (w *WebSocketReporter) sendResponse(response CommandResponse) {
	w.connMutex.Lock()
	defer w.connMutex.Unlock()

	if w.conn == nil || !w.connected {
		fmt.Printf("❌ 无法发送响应：连接未建立\n")
		return
	}

	jsonData, err := json.Marshal(response)
	if err != nil {
		fmt.Printf("❌ 序列化响应失败: %v\n", err)
		return
	}

	var messageData []byte

	// 如果有加密器，则加密数据
	if w.aesCrypto != nil {
		encryptedData, err := w.aesCrypto.Encrypt(jsonData)
		if err != nil {
			fmt.Printf("⚠️ 加密响应失败，发送原始数据: %v\n", err)
			messageData = jsonData
		} else {
			// 创建加密消息包装器
			encryptedMessage := map[string]interface{}{
				"encrypted": true,
				"data":      encryptedData,
				"timestamp": time.Now().Unix(),
			}
			messageData, err = json.Marshal(encryptedMessage)
			if err != nil {
				fmt.Printf("⚠️ 序列化加密响应失败，发送原始数据: %v\n", err)
				messageData = jsonData
			}
		}
	} else {
		messageData = jsonData
	}

	// 检查消息大小，如果超过10MB则记录警告
	if len(messageData) > 10*1024*1024 {
		fmt.Printf("⚠️ 响应消息过大 (%.2f MB)，可能会被拒绝\n", float64(len(messageData))/(1024*1024))
	}

	// 设置较长的写入超时，以应对大消息
	timeout := 5 * time.Second
	if len(messageData) > 1024*1024 {
		timeout = 30 * time.Second
	}

	w.conn.SetWriteDeadline(time.Now().Add(timeout))
	if err := w.conn.WriteMessage(websocket.TextMessage, messageData); err != nil {
		fmt.Printf("❌ 发送响应失败: %v\n", err)
		w.connected = false
	}
}

// sendErrorResponse 发送错误响应
func (w *WebSocketReporter) sendErrorResponse(responseType, message string) {
	response := CommandResponse{
		Type:    responseType,
		Success: false,
		Message: message,
	}
	w.sendResponse(response)
}

// getUptime 获取系统开机时间（秒）
func getUptime() uint64 {
	uptime, err := host.Uptime()
	if err != nil {
		return 0
	}
	return uptime
}

// getNetworkStats 获取网络统计信息
func getNetworkStats() NetworkStats {
	var stats NetworkStats

	ioCounters, err := psnet.IOCounters(true)
	if err != nil {
		fmt.Printf("获取网络统计失败: %v\n", err)
		return stats
	}

	// 汇总所有非回环接口的流量
	for _, io := range ioCounters {
		// 跳过回环接口
		if io.Name == "lo" || strings.HasPrefix(io.Name, "lo") {
			continue
		}

		stats.BytesReceived += io.BytesRecv
		stats.BytesTransmitted += io.BytesSent
	}

	return stats
}

// getCPUInfo 获取CPU信息
func getCPUInfo() CPUInfo {
	var cpuInfo CPUInfo

	// 获取CPU使用率
	percentages, err := cpu.Percent(time.Second, false)
	if err == nil && len(percentages) > 0 {
		cpuInfo.Usage = percentages[0]
	}

	return cpuInfo
}

// getMemoryInfo 获取内存信息
func getMemoryInfo() MemoryInfo {
	var memInfo MemoryInfo

	vmStat, err := mem.VirtualMemory()
	if err != nil {
		return memInfo
	}

	memInfo.Usage = vmStat.UsedPercent

	return memInfo
}

// getExtendedSystemInfo collects node metrics without touching GOST services,
// forwarding rules or network configuration. Failed probes remain nil so the
// panel can distinguish unavailable data from a real zero value.
func getExtendedSystemInfo() ExtendedSystemInfo {
	extendedSystemInfoCache.Lock()
	defer extendedSystemInfoCache.Unlock()

	if !extendedSystemInfoCache.collectedAt.IsZero() &&
		time.Since(extendedSystemInfoCache.collectedAt) < extendedMetricInterval {
		return extendedSystemInfoCache.value
	}

	info := ExtendedSystemInfo{}
	if vmStat, err := mem.VirtualMemory(); err == nil {
		info.MemoryTotal = vmStat.Total
		info.MemoryUsed = uint64Ptr(vmStat.Used)
		info.MemoryAvailable = uint64Ptr(vmStat.Available)
		info.MemoryCached = uint64Ptr(vmStat.Cached)
	}
	if swapStat, err := mem.SwapMemory(); err == nil {
		info.SwapUsed = uint64Ptr(swapStat.Used)
		info.SwapTotal = uint64Ptr(swapStat.Total)
	}
	if cores, err := cpu.Counts(true); err == nil && cores > 0 {
		info.CPUCores = cores
	}
	if diskUsage, err := disk.Usage("/"); err == nil {
		info.DiskTotal = diskUsage.Total
		info.DiskUsed = uint64Ptr(diskUsage.Used)
		info.DiskUsedPercent = float64Ptr(diskUsage.UsedPercent)
	}
	if avg, err := load.Avg(); err == nil {
		info.Load1 = float64Ptr(avg.Load1)
	}

	var memStats runtime.MemStats
	runtime.ReadMemStats(&memStats)
	info.AgentHeapAlloc = uint64Ptr(memStats.HeapAlloc)
	info.Goroutines = uint64Ptr(uint64(runtime.NumGoroutine()))
	if currentProcess, err := process.NewProcess(int32(os.Getpid())); err == nil {
		if memoryInfo, err := currentProcess.MemoryInfo(); err == nil && memoryInfo != nil {
			info.AgentRSS = uint64Ptr(memoryInfo.RSS)
		}
	}
	info.TCPConnections, info.UDPConnections = getAgentConnectionCounts()
	queued, limit, dropped := udp.QueueStats()
	info.UDPQueuedBytes = uint64Ptr(queued)
	info.UDPQueueByteLimit = uint64Ptr(limit)
	info.UDPQueueDrops = uint64Ptr(dropped)
	// Sample only during cached detailed metrics, never on packet forwarding.
	muxStats := mux.StatsSnapshot()
	info.MuxMetricsEnabled = &muxStats.Enabled
	if muxStats.Enabled {
		info.MuxSessionsCurrent = uint64Ptr(muxStats.SessionsCurrent)
		info.MuxStreamsCurrent = uint64Ptr(muxStats.StreamsCurrent)
		info.MuxSessionsCreated = uint64Ptr(muxStats.SessionsCreated)
		info.MuxSessionsClosed = uint64Ptr(muxStats.SessionsClosed)
	}
	info.TCPTuningMode, info.TCPTuningMinimum, info.TCPTuningMaximum, info.TCPTuningCurrent, info.TCPTuningReason = getTCPTuningStatus()

	extendedSystemInfoCache.value = info
	extendedSystemInfoCache.collectedAt = time.Now()
	return info
}

// getAgentConnectionCounts intentionally looks only at this process. A GOST
// agent embeds the forwarding services, so this avoids mixing SSH, web panels,
// databases and other programs running on the node into the displayed count.
func getAgentConnectionCounts() (*uint64, *uint64) {
	pid := int32(os.Getpid())
	var tcpCount uint64
	if connections, err := psnet.ConnectionsPid("tcp", pid); err == nil {
		for _, connection := range connections {
			if strings.EqualFold(connection.Status, "ESTABLISHED") {
				tcpCount++
			}
		}
	} else {
		return nil, nil
	}

	var udpCount uint64
	if connections, err := psnet.ConnectionsPid("udp", pid); err == nil {
		for _, connection := range connections {
			if connection.Laddr.Port != 0 {
				udpCount++
			}
		}
	} else {
		return uint64Ptr(tcpCount), nil
	}
	return uint64Ptr(tcpCount), uint64Ptr(udpCount)
}

func uint64Ptr(value uint64) *uint64 {
	return &value
}

func float64Ptr(value float64) *float64 {
	return &value
}

// getTCPTuningStatus reads only the small status file written by the optional
// installer-side memory guard. Missing data is normal for old agents and for
// nodes using a fixed TCP profile, so callers receive nil instead of fake zero
// values. This function runs through the existing five-second metric cache.
func getTCPTuningStatus() (*string, *string, *string, *string, *string) {
	data, err := os.ReadFile("tcp-tuning-status.json")
	if err != nil {
		return nil, nil, nil, nil, nil
	}
	var status struct {
		Mode    string `json:"mode"`
		Minimum string `json:"minimum"`
		Maximum string `json:"maximum"`
		Current string `json:"current"`
		Reason  string `json:"reason"`
	}
	if err := json.Unmarshal(data, &status); err != nil {
		return nil, nil, nil, nil, nil
	}
	stringOrNil := func(value string) *string {
		if strings.TrimSpace(value) == "" {
			return nil
		}
		copy := value
		return &copy
	}
	return stringOrNil(status.Mode), stringOrNil(status.Minimum), stringOrNil(status.Maximum),
		stringOrNil(status.Current), stringOrNil(status.Reason)
}

// StartWebSocketReporterWithConfig 使用配置字段启动WebSocket报告器
func StartWebSocketReporterWithConfig(addr string, secret string, http int, tls int, socks int, version string) *WebSocketReporter {

	// 预先校验地址。后续重连仍会从 config.json 读取最新协议开关。
	fullURL, err := buildSystemInfoWebSocketURL(addr, version, http, tls, socks)
	if err != nil {
		fmt.Printf("❌ WebSocket地址无效: %v\n", err)
		fullURL = ""
	} else if parsedURL, parseErr := url.Parse(fullURL); parseErr == nil {
		// 不在日志输出 query，避免泄露节点密钥。
		fmt.Printf("🔗 WebSocket连接目标: %s://%s%s\n", parsedURL.Scheme, parsedURL.Host, parsedURL.Path)
	}

	reporter := NewWebSocketReporter(fullURL, secret)
	// 保存 addr, secret, version 供重连时使用
	reporter.addr = addr
	reporter.secret = secret
	reporter.version = version
	reporter.runtimeConfig = runtimeconfig.New(reporter.ctx, "config.json", addr, secret)
	reporter.runtimeConfig.Start()
	reporter.Start()
	return reporter
}

// handleTcpPing 处理TCP ping诊断命令
func (w *WebSocketReporter) handleTcpPing(data interface{}) (TcpPingResponse, error) {
	jsonData, err := json.Marshal(data)
	if err != nil {
		return TcpPingResponse{}, fmt.Errorf("序列化TCP ping数据失败: %v", err)
	}

	var req TcpPingRequest
	if err := json.Unmarshal(jsonData, &req); err != nil {
		return TcpPingResponse{}, fmt.Errorf("解析TCP ping请求失败: %v", err)
	}

	// 验证IP地址格式
	if net.ParseIP(req.IP) == nil && !isValidHostname(req.IP) {
		return TcpPingResponse{
			IP:           req.IP,
			Port:         req.Port,
			Success:      false,
			ErrorMessage: "无效的IP地址或主机名",
			RequestId:    req.RequestId,
		}, nil
	}

	// 验证端口范围
	if req.Port <= 0 || req.Port > 65535 {
		return TcpPingResponse{
			IP:           req.IP,
			Port:         req.Port,
			Success:      false,
			ErrorMessage: "无效的端口号，范围应为1-65535",
			RequestId:    req.RequestId,
		}, nil
	}

	// 设置默认值
	if req.Count <= 0 {
		req.Count = 4
	}
	if req.Timeout <= 0 {
		req.Timeout = 5000 // 默认5秒超时
	}

	// 执行TCP ping操作
	avgTime, packetLoss, err := tcpPingHost(req.IP, req.Port, req.Count, req.Timeout)

	response := TcpPingResponse{
		IP:        req.IP,
		Port:      req.Port,
		RequestId: req.RequestId,
	}

	if err != nil {
		response.Success = false
		response.ErrorMessage = err.Error()
	} else {
		response.Success = true
		response.AverageTime = avgTime
		response.PacketLoss = packetLoss
	}

	return response, nil
}

// tcpPingHost 执行TCP连接测试，返回平均连接时间和失败率
func tcpPingHost(ip string, port int, count int, timeoutMs int) (float64, float64, error) {
	var totalTime float64
	var successCount int

	timeout := time.Duration(timeoutMs) * time.Millisecond

	// 使用net.JoinHostPort来正确处理IPv4、IPv6和域名
	// 它会自动为IPv6地址添加方括号
	target := net.JoinHostPort(ip, fmt.Sprintf("%d", port))

	fmt.Printf("🔍 开始TCP ping测试: %s，次数: %d，超时: %dms\n", target, count, timeoutMs)

	// 如果是域名，先解析一次DNS，避免每次连接都重新解析导致延迟累加
	if net.ParseIP(ip) == nil {
		// 是域名，需要解析
		fmt.Printf("🔍 检测到域名，正在解析DNS...\n")
		dnsStart := time.Now()

		addrs, err := net.LookupHost(ip)
		dnsDuration := time.Since(dnsStart)

		if err != nil {
			return 0, 100.0, fmt.Errorf("DNS解析失败: %v", err)
		}
		if len(addrs) == 0 {
			return 0, 100.0, fmt.Errorf("DNS解析未返回任何IP地址")
		}

		fmt.Printf("✅ DNS解析完成 (%.2fms)，解析到 %d 个IP: %v\n",
			dnsDuration.Seconds()*1000, len(addrs), addrs)

		// 使用第一个解析到的IP进行测试
		target = net.JoinHostPort(addrs[0], fmt.Sprintf("%d", port))
		fmt.Printf("🎯 使用IP地址进行测试: %s\n", target)
	} else {
		fmt.Printf("🎯 使用IP地址进行测试: %s\n", target)
	}

	for i := 0; i < count; i++ {
		start := time.Now()

		// 创建带超时的TCP连接
		conn, err := net.DialTimeout("tcp", target, timeout)

		elapsed := time.Since(start)

		if err != nil {
			fmt.Printf("  第%d次连接失败: %v (%.2fms)\n", i+1, err, elapsed.Seconds()*1000)
		} else {
			fmt.Printf("  第%d次连接成功: %.2fms\n", i+1, elapsed.Seconds()*1000)
			conn.Close()
			totalTime += elapsed.Seconds() * 1000 // 转换为毫秒
			successCount++
		}

		// 如果不是最后一次，等待一下再进行下次测试
		if i < count-1 {
			time.Sleep(100 * time.Millisecond)
		}
	}

	if successCount == 0 {
		return 0, 100.0, fmt.Errorf("所有TCP连接尝试都失败")
	}

	avgTime := totalTime / float64(successCount)
	packetLoss := float64(count-successCount) / float64(count) * 100

	fmt.Printf("✅ TCP ping完成: 平均连接时间 %.2fms，失败率 %.1f%%\n", avgTime, packetLoss)

	return avgTime, packetLoss, nil
}

// isValidHostname 验证主机名格式
func isValidHostname(hostname string) bool {
	if len(hostname) == 0 || len(hostname) > 253 {
		return false
	}

	// 简单的主机名验证
	for _, r := range hostname {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') ||
			(r >= '0' && r <= '9') || r == '-' || r == '.') {
			return false
		}
	}

	return true
}

// preprocessDurationFields 预处理 JSON 数据中的 duration 字段
func (w *WebSocketReporter) preprocessDurationFields(jsonData []byte) ([]byte, error) {
	var rawData interface{}
	if err := json.Unmarshal(jsonData, &rawData); err != nil {
		return nil, err
	}

	// 递归处理 duration 字段
	processed := w.processDurationInData(rawData)

	return json.Marshal(processed)
}

// processDurationInData 递归处理数据中的 duration 字段
func (w *WebSocketReporter) processDurationInData(data interface{}) interface{} {
	switch v := data.(type) {
	case []interface{}:
		// 处理数组
		for i, item := range v {
			v[i] = w.processDurationInData(item)
		}
		return v
	case map[string]interface{}:
		// 处理对象
		for key, value := range v {
			if key == "selector" {
				// 处理 selector 对象中的 failTimeout
				if selectorObj, ok := value.(map[string]interface{}); ok {
					if failTimeoutVal, exists := selectorObj["failTimeout"]; exists {
						if failTimeoutStr, ok := failTimeoutVal.(string); ok {
							// 将字符串格式的 duration 转换为纳秒数
							if duration, err := time.ParseDuration(failTimeoutStr); err == nil {
								selectorObj["failTimeout"] = int64(duration)
							}
						}
					}
				}
			}
			v[key] = w.processDurationInData(value)
		}
		return v
	default:
		return v
	}
}
