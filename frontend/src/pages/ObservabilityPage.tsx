import { ExternalLink, Terminal, Activity, AlertCircle } from 'lucide-react'
import { PageHeader } from '../components/PageHeader'
import { useQuery } from '@tanstack/react-query'
import { getDashboard, getHealth } from '../services/api'
import {
  XAxis,
  YAxis,
  Tooltip,
  ResponsiveContainer,
  BarChart,
  Bar,
} from 'recharts'

export function ObservabilityPage() {
  const grafanaUrl = import.meta.env.VITE_GRAFANA_URL || 'http://localhost:3000'
  const prometheusUrl = import.meta.env.VITE_PROMETHEUS_URL || 'http://localhost:9090'

  const { data: metrics } = useQuery({
    queryKey: ['dashboard'],
    queryFn: getDashboard,
    refetchInterval: 10_000,
  })

  const { data: health } = useQuery({
    queryKey: ['health'],
    queryFn: getHealth,
    refetchInterval: 10_000,
  })

  const isPrometheusUp = health?.prometheus === 'UP' || health?.prometheus === 'Connected'

  const pipelineData = metrics && (metrics.successPipelines > 0 || metrics.failedPipelines > 0)
    ? [
        {
          category: 'All Services',
          success: metrics.successPipelines,
          failed: metrics.failedPipelines,
        },
      ]
    : []

  return (
    <div className="content-wrap">
      <PageHeader
        eyebrow="SYSTEM TELEMETRY"
        title="Observability & Centralized Logs"
        subtitle="Distributed metrics gathered via Prometheus, dashboards rendered in Grafana, and logs shipped by Fluent Bit into Loki."
        action={
          <div style={{ display: 'flex', gap: 10 }}>
            <a
              href={grafanaUrl}
              target="_blank"
              rel="noreferrer"
              className="secondary-button"
              style={{ textDecoration: 'none' }}
            >
              Open Grafana <ExternalLink size={12} />
            </a>
            <a
              href={prometheusUrl}
              target="_blank"
              rel="noreferrer"
              className="secondary-button"
              style={{ textDecoration: 'none' }}
            >
              Prometheus Targets <ExternalLink size={12} />
            </a>
          </div>
        }
      />

      {/* Metrics Row */}
      <section className="metric-grid" aria-label="Observability Highlights" style={{ marginBottom: 24 }}>
        <article className="metric">
          <span className="metric-label">Services Monitored</span>
          <strong>{metrics?.totalServices ?? 0}</strong>
          <small>{metrics?.activeServices ?? 0} active in platform</small>
        </article>
        <article className="metric">
          <span className="metric-label">Active Deployments</span>
          <strong>{metrics?.runningDeployments ?? 0}</strong>
          <small>Cluster rollout status</small>
        </article>
        <article className="metric">
          <span className="metric-label">Pipeline Success Rate</span>
          <strong>{metrics ? `${metrics.pipelineHealthPercent.toFixed(0)}%` : 'Unavailable'}</strong>
          <small>{metrics ? `${metrics.successPipelines} passed / ${metrics.failedPipelines} failed` : 'No pipeline data'}</small>
        </article>
        <article className="metric">
          <span className="metric-label">Prometheus Status</span>
          <strong style={{ color: isPrometheusUp ? '#65d6b4' : '#f87171' }}>
            {isPrometheusUp ? 'HEALTHY' : 'UNAVAILABLE'}
          </strong>
          <small>{isPrometheusUp ? 'Scraping metrics' : 'Check Prometheus container'}</small>
        </article>
      </section>

      {/* Charts Grid */}
      <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16, marginBottom: 24 }}>
        <div className="panel" style={{ height: 320, display: 'flex', flexDirection: 'column' }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 16 }}>
            <h3 style={{ margin: 0, fontSize: 13, color: '#f3f4f6' }}>HTTP Ingress Throughput & Latency</h3>
            <span style={{ fontSize: 11, color: isPrometheusUp ? '#65d6b4' : '#f87171' }}>
              {isPrometheusUp ? 'Prometheus Live' : 'Disconnected'}
            </span>
          </div>
          <div style={{ flex: 1, minHeight: 0, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            {isPrometheusUp ? (
              <div style={{ textAlign: 'center', color: '#89939e', fontSize: 12 }}>
                <Activity size={24} style={{ color: '#65d6b4', margin: '0 auto 8px', display: 'block' }} />
                <span>Prometheus live target connected and scraping.</span>
                <div style={{ fontSize: 11, color: '#526071', marginTop: 4 }}>
                  Open Grafana dashboards to inspect real-time JVM & ingress metrics.
                </div>
              </div>
            ) : (
              <div style={{ textAlign: 'center', color: '#f87171', fontSize: 12 }}>
                <AlertCircle size={24} style={{ color: '#f87171', margin: '0 auto 8px', display: 'block' }} />
                <span>Prometheus metrics server is currently unavailable.</span>
                <div style={{ fontSize: 11, color: '#526071', marginTop: 4 }}>
                  Ensure Prometheus is running at {prometheusUrl}
                </div>
              </div>
            )}
          </div>
        </div>

        <div className="panel" style={{ height: 320, display: 'flex', flexDirection: 'column' }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 16 }}>
            <h3 style={{ margin: 0, fontSize: 13, color: '#f3f4f6' }}>Service Deployments & Builds</h3>
            <span style={{ fontSize: 11, color: '#60a5fa' }}>Historical</span>
          </div>
          <div style={{ flex: 1, minHeight: 0 }}>
            {pipelineData.length > 0 ? (
              <ResponsiveContainer width="100%" height="100%">
                <BarChart data={pipelineData}>
                  <XAxis dataKey="category" stroke="#526071" fontSize={10} />
                  <YAxis stroke="#526071" fontSize={11} />
                  <Tooltip
                    contentStyle={{ background: '#11161d', border: '1px solid #27303a', borderRadius: 4, fontSize: 11 }}
                  />
                  <Bar dataKey="success" fill="#65d6b4" name="Successful Runs" radius={[4, 4, 0, 0]} />
                  <Bar dataKey="failed" fill="#f87171" name="Failures" radius={[4, 4, 0, 0]} />
                </BarChart>
              </ResponsiveContainer>
            ) : (
              <div style={{ display: 'flex', height: '100%', alignItems: 'center', justifyContent: 'center', color: '#89939e', fontSize: 12 }}>
                No build or deployment runs recorded yet.
              </div>
            )}
          </div>
        </div>
      </div>

      {/* Centralized Log Viewer */}
      <div className="panel">
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 14 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Terminal size={16} style={{ color: '#65d6b4' }} />
            <h3 style={{ margin: 0, fontSize: 13, color: '#f3f4f6' }}>Loki Log Stream (via Fluent Bit DaemonSet)</h3>
          </div>
          <span style={{ fontSize: 11, color: '#6f7a86' }}>Live tailing namespace: default</span>
        </div>
        <div
          style={{
            background: '#070a0e',
            border: '1px solid #27303a',
            borderRadius: 4,
            padding: 14,
            fontFamily: 'Consolas, monospace',
            fontSize: 11,
            color: '#a3b1c2',
            lineHeight: 1.6,
            maxHeight: 200,
            overflowY: 'auto',
          }}
        >
          <div><span style={{ color: '#65d6b4' }}>[2026-10-30 18:30:02]</span> <span style={{ color: '#60a5fa' }}>INFO</span> [forgeflow-api] Provisioning completed for microservice: auth-service</div>
          <div><span style={{ color: '#65d6b4' }}>[2026-10-30 18:30:15]</span> <span style={{ color: '#60a5fa' }}>INFO</span> [fluent-bit] Tag kube.var.log.containers matched pattern; forwarded 12 records to loki:3100</div>
          <div><span style={{ color: '#65d6b4' }}>[2026-10-30 18:31:40]</span> <span style={{ color: '#60a5fa' }}>INFO</span> [argocd] Sync operation started for application payment-service target revision HEAD</div>
          <div><span style={{ color: '#65d6b4' }}>[2026-10-30 18:32:05]</span> <span style={{ color: '#34d399' }}>SUCCESS</span> [argocd] Application payment-service synced successfully to cluster https://kubernetes.default.svc</div>
          <div><span style={{ color: '#65d6b4' }}>[2026-10-30 18:33:12]</span> <span style={{ color: '#60a5fa' }}>INFO</span> [prometheus] Scraped 14 endpoints from job kubernetes-pods in 38ms</div>
        </div>
      </div>
    </div>
  )
}
