import { useEffect, useState } from 'react'
import {
  BookOpen,
  Link2,
  Upload,
  Library,
  Settings,
  Sparkles,
  ArrowLeft,
  ChevronRight,
  ChevronLeft,
  Trash2,
  Languages,
  Smartphone,
  Plus,
} from 'lucide-react'

const API = '/api'

export default function App() {
  const [tab, setTab] = useState('translate') // 'translate' | 'reader' | 'library' | 'settings'
  const [urlInput, setUrlInput] = useState('')
  const [seriesInput, setSeriesInput] = useState('')
  const [chapterInput, setChapterInput] = useState('')
  const [selectedFiles, setSelectedFiles] = useState([])
  const [job, setJob] = useState(null)
  const [errorMsg, setErrorMsg] = useState('')

  // Series batch state
  const [seriesInfo, setSeriesInfo] = useState(null) // { series_title, chapters: [...] }
  const [selectedUrls, setSelectedUrls] = useState([])
  const [inspectingSeries, setInspectingSeries] = useState(false)
  const [batchJob, setBatchJob] = useState(null)

  // Reader state
  const [activeChapter, setActiveChapter] = useState(null)
  const [viewSide, setViewSide] = useState('fr') // 'fr' | 'orig'
  const [showControls, setShowControls] = useState(true)

  // Library & Settings state
  const [chapters, setChapters] = useState([])
  const [selectedLibrarySeries, setSelectedLibrarySeries] = useState(null)
  const [settings, setSettings] = useState({
    provider: 'gemini',
    gemini_api_key: '',
    gemini_model: 'gemini-2.5-flash',
    ollama_url: 'http://localhost:11434',
    ollama_model: 'qwen2.5:7b',
    openai_api_key: '',
    openai_base_url: 'https://api.openai.com/v1',
    openai_model: 'gpt-4o-mini',
    font_scale: 1.0,
    slice_tall_images: true,
  })
  const [localIp, setLocalIp] = useState('')
  const [savedNotice, setSavedNotice] = useState('')

  // Glossary state
  const [glossaries, setGlossaries] = useState([])
  const [glossarySeries, setGlossarySeries] = useState('')
  const [glossaryTone, setGlossaryTone] = useState('naturel, fluide, style scantrad webtoon français')
  const [glossaryTerms, setGlossaryTerms] = useState([]) // [{en, fr}]

  useEffect(() => {
    fetchChapters()
    fetchSettings()
    fetchGlossaries()
    fetch(`${API}/network-info`)
      .then((r) => r.json())
      .then((d) => setLocalIp(d.local_ip || ''))
      .catch(() => {})
  }, [])

  // Poll active translation job
  useEffect(() => {
    if (!job || job.status === 'done' || job.status === 'error') return
    const timer = setInterval(async () => {
      try {
        const res = await fetch(`${API}/jobs/${job.job_id}`)
        if (!res.ok) return
        const data = await res.json()
        setJob(data)
        if (data.status === 'done' && data.meta) {
          clearInterval(timer)
          await fetchChapters()
          openChapter(data.meta)
        } else if (data.status === 'error') {
          clearInterval(timer)
          setErrorMsg(data.error || 'Erreur pendant la traduction.')
        }
      } catch {
        // retry on next tick
      }
    }, 900)
    return () => clearInterval(timer)
  }, [job])

  // Poll active batch translation job
  useEffect(() => {
    if (!batchJob || batchJob.status === 'done') return
    const timer = setInterval(async () => {
      try {
        const res = await fetch(`${API}/batch/${batchJob.batch_id}`)
        if (!res.ok) return
        const data = await res.json()
        setBatchJob(data)
        await fetchChapters()
        if (data.status === 'done') {
          clearInterval(timer)
        }
      } catch {}
    }, 1500)
    return () => clearInterval(timer)
  }, [batchJob])

  async function fetchChapters() {
    try {
      const r = await fetch(`${API}/chapters`)
      const d = await r.json()
      setChapters(d.chapters || [])
    } catch {}
  }

  async function fetchSettings() {
    try {
      const r = await fetch(`${API}/settings`)
      const d = await r.json()
      setSettings(d)
    } catch {}
  }

  async function fetchGlossaries() {
    try {
      const r = await fetch(`${API}/glossaries`)
      const d = await r.json()
      setGlossaries(d.glossaries || [])
    } catch {}
  }

  function openChapter(meta) {
    setActiveChapter(meta)
    setViewSide('fr')
    setShowControls(true)
    setTab('reader')
    window.scrollTo({ top: 0, behavior: 'instant' })
  }

  async function handleInspectSeries() {
    const clean = urlInput.trim()
    if (!clean) return
    setErrorMsg('')
    setSeriesInfo(null)
    setInspectingSeries(true)
    try {
      const r = await fetch(`${API}/series/inspect`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ url: clean }),
      })
      const d = await r.json()
      if (!r.ok) throw new Error(d.detail || 'Impossible de lister les chapitres.')
      setSeriesInfo(d)
      setSelectedUrls((d.chapters || []).filter((c) => !c.cached).map((c) => c.url))
    } catch (e) {
      setErrorMsg(e.message)
    } finally {
      setInspectingSeries(false)
    }
  }

  async function startBatchTranslate(urlsToRun) {
    if (!seriesInfo || !urlsToRun.length) return
    setErrorMsg('')
    try {
      const r = await fetch(`${API}/series/translate-batch`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          series_title: seriesInfo.series_title,
          chapter_urls: urlsToRun,
        }),
      })
      const d = await r.json()
      if (!r.ok) throw new Error(d.detail || 'Erreur batch')
      setBatchJob({
        batch_id: d.batch_id,
        series_title: seriesInfo.series_title,
        status: 'running',
        total: d.total,
        completed: 0,
        current_title: 'Démarrage...',
        current_progress: 0,
        errors: [],
      })
    } catch (e) {
      setErrorMsg(e.message)
    }
  }

  async function startUrlTranslate(targetUrl, force = false) {
    const clean = (targetUrl || urlInput).trim()
    if (!clean) return
    setErrorMsg('')
    setJob({ status: 'fetching', step: 'Lancement...', progress: 3 })
    try {
      const r = await fetch(`${API}/translate/url`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ url: clean, force_retranslate: force }),
      })
      const d = await r.json()
      if (!r.ok) throw new Error(d.detail || 'Erreur serveur')
      if (d.cached) {
        const chRes = await fetch(`${API}/chapters/${d.chapter_id}`)
        const meta = await chRes.json()
        setJob(null)
        openChapter(meta)
      } else {
        setJob({ job_id: d.job_id, status: 'fetching', step: 'Récupération des planches...', progress: 8 })
      }
    } catch (e) {
      setJob(null)
      setErrorMsg(e.message)
    }
  }

  async function startUploadTranslate(e) {
    e.preventDefault()
    if (!selectedFiles.length) return
    setErrorMsg('')
    const form = new FormData()
    form.append('series_title', seriesInput || 'Webtoon Local')
    form.append('chapter_title', chapterInput || 'Chapitre Importé')
    for (const f of selectedFiles) {
      form.append('files', f)
    }
    setJob({ status: 'ocr', step: 'Envoi des fichiers...', progress: 5 })
    try {
      const r = await fetch(`${API}/translate/upload`, {
        method: 'POST',
        body: form,
      })
      const d = await r.json()
      if (!r.ok) throw new Error(d.detail || 'Erreur import')
      setJob({ job_id: d.job_id, status: 'ocr', step: 'Analyse des planches...', progress: 10 })
    } catch (err) {
      setJob(null)
      setErrorMsg(err.message)
    }
  }

  async function removeChapter(id) {
    await fetch(`${API}/chapters/${id}`, { method: 'DELETE' })
    fetchChapters()
  }

  async function handleSaveSettings(e) {
    e.preventDefault()
    await fetch(`${API}/settings`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(settings),
    })
    setSavedNotice('Réglages sauvegardés !')
    setTimeout(() => setSavedNotice(''), 2500)
  }

  function loadGlossaryIntoEditor(g) {
    setGlossarySeries(g.series_title)
    setGlossaryTone(g.tone || '')
    const arr = Object.entries(g.terms || {}).map(([en, fr]) => ({ en, fr }))
    setGlossaryTerms(arr.length ? arr : [{ en: '', fr: '' }])
  }

  async function handleSaveGlossary(e) {
    e.preventDefault()
    if (!glossarySeries.trim()) return
    const termsObj = {}
    for (const t of glossaryTerms) {
      if (t.en.trim() && t.fr.trim()) {
        termsObj[t.en.trim()] = t.fr.trim()
      }
    }
    await fetch(`${API}/glossaries`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        series_title: glossarySeries.trim(),
        tone: glossaryTone,
        terms: termsObj,
        notes: '',
      }),
    })
    fetchGlossaries()
    setSavedNotice('Glossaire enregistré !')
    setTimeout(() => setSavedNotice(''), 2500)
  }

  const isTranslating = job && job.status !== 'done' && job.status !== 'error'

  return (
    <div className={`app-shell ${tab === 'reader' ? 'reader-active' : ''}`}>
      {tab !== 'reader' && (
        <header className="header">
          <div className="brand">
            <BookOpen size={22} color="#818cf8" />
            <span>ScanFlow</span>
            <span className="brand-badge">FR</span>
          </div>
          {localIp && (
            <span className="tag" title="Ouvre cette adresse sur ton téléphone (même Wi-Fi)">
              <Smartphone size={12} style={{ verticalAlign: '-2px', marginRight: 4 }} />
              {localIp}:8000
            </span>
          )}
        </header>
      )}

      {/* TAB 1: TRANSLATE */}
      {tab === 'translate' && (
        <main className="container">
          <div className="card">
            <h2 className="card-title">
              <Link2 size={18} color="#818cf8" />
              Traduire depuis un lien (Chapitre ou Série complète)
            </h2>
            <p className="muted" style={{ marginTop: 0 }}>
              Colle l'URL d'un chapitre précis OU la page d'accueil d'un webtoon pour récupérer et traduire tous ses chapitres en une fois.
            </p>
            <div className="col">
              <input
                className="input"
                type="url"
                placeholder="https://rinkocomics.com/comic/... ou mangadex.org/..."
                value={urlInput}
                onChange={(e) => setUrlInput(e.target.value)}
              />
              <div className="row">
                <button
                  className="btn btn-primary"
                  style={{ flex: 1 }}
                  disabled={isTranslating || inspectingSeries || !urlInput.trim()}
                  onClick={() => startUrlTranslate(urlInput)}
                >
                  <Sparkles size={17} />
                  {isTranslating ? 'En cours...' : 'Ce chapitre'}
                </button>
                <button
                  className="btn btn-secondary"
                  style={{ flex: 1 }}
                  disabled={isTranslating || inspectingSeries || !urlInput.trim()}
                  onClick={handleInspectSeries}
                >
                  <Library size={17} />
                  {inspectingSeries ? 'Recherche...' : 'Toute la série'}
                </button>
              </div>
            </div>
          </div>

          {seriesInfo && (
            <div className="card">
              <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
                <strong style={{ fontSize: '1rem' }}>{seriesInfo.series_title}</strong>
                <span className="tag">{seriesInfo.chapters.length} chapitres</span>
              </div>
              <div className="row" style={{ marginBottom: 10 }}>
                <button
                  className="btn btn-primary"
                  style={{ flex: 1 }}
                  disabled={batchJob?.status === 'running' || selectedUrls.length === 0}
                  onClick={() => startBatchTranslate(selectedUrls)}
                >
                  <Sparkles size={17} />
                  Tout traduire ({selectedUrls.length})
                </button>
                <button
                  className="btn btn-secondary"
                  style={{ padding: '10px 12px', fontSize: '0.82rem' }}
                  onClick={() => {
                    if (selectedUrls.length === seriesInfo.chapters.length) {
                      setSelectedUrls([])
                    } else {
                      setSelectedUrls(seriesInfo.chapters.map((c) => c.url))
                    }
                  }}
                >
                  {selectedUrls.length === seriesInfo.chapters.length ? 'Aucun' : 'Tous'}
                </button>
              </div>
              <div style={{ maxHeight: 240, overflowY: 'auto', display: 'flex', flexDirection: 'column', gap: 6 }}>
                {seriesInfo.chapters.map((ch) => {
                  const checked = selectedUrls.includes(ch.url)
                  return (
                    <label
                      key={ch.url}
                      className="row"
                      style={{
                        padding: '8px 10px',
                        borderRadius: 10,
                        background: 'var(--surface-2)',
                        cursor: 'pointer',
                        justifyContent: 'space-between',
                      }}
                    >
                      <span className="row" style={{ gap: 8 }}>
                        <input
                          type="checkbox"
                          checked={checked}
                          onChange={() =>
                            setSelectedUrls((prev) =>
                              checked ? prev.filter((u) => u !== ch.url) : [...prev, ch.url]
                            )
                          }
                        />
                        <span style={{ fontSize: '0.88rem' }}>{ch.title}</span>
                      </span>
                      {ch.cached && <span className="tag" style={{ color: '#6ee7b7' }}>Déjà traduit</span>}
                    </label>
                  )
                })}
              </div>
            </div>
          )}

          {batchJob && (
            <div className="card">
              <div className="row" style={{ justifyContent: 'space-between' }}>
                <strong>Série : {batchJob.series_title}</strong>
                <span className="tag">
                  {batchJob.completed}/{batchJob.total} chapitres
                </span>
              </div>
              <div className="progress-track">
                <div
                  className="progress-fill"
                  style={{
                    width: `${Math.max(
                      5,
                      Math.round(((batchJob.completed + (batchJob.current_progress || 0) / 100) / Math.max(1, batchJob.total)) * 100)
                    )}%`,
                  }}
                />
              </div>
              <div className="row" style={{ justifyContent: 'space-between', marginTop: 6 }}>
                <span className="muted" style={{ fontSize: '0.82rem' }}>{batchJob.current_title}</span>
                <button
                  className="btn btn-secondary"
                  style={{ padding: '6px 12px', fontSize: '0.8rem' }}
                  onClick={() => setTab('library')}
                >
                  Lire prêts ({chapters.length})
                </button>
              </div>
            </div>
          )}

          {isTranslating && (
            <div className="card">
              <div className="row" style={{ justifyContent: 'space-between' }}>
                <strong>{job.series_title || 'Traitement du chapitre'}</strong>
                <span className="tag">{job.progress || 0}%</span>
              </div>
              <div className="progress-track">
                <div className="progress-fill" style={{ width: `${job.progress || 5}%` }} />
              </div>
              <div className="muted">{job.step}</div>
            </div>
          )}

          {errorMsg && (
            <div className="card" style={{ borderColor: 'rgba(239,68,68,0.5)' }}>
              <strong style={{ color: '#fca5a5' }}>Erreur</strong>
              <p className="muted" style={{ margin: '6px 0 0', color: '#fecaca' }}>{errorMsg}</p>
            </div>
          )}

          <div className="card">
            <h2 className="card-title">
              <Upload size={18} color="#10b981" />
              Ou importer un fichier local (CBZ / ZIP / Images)
            </h2>
            <form className="col" onSubmit={startUploadTranslate}>
              <input
                className="input"
                type="text"
                placeholder="Nom de la série (ex: Solo Leveling)"
                value={seriesInput}
                onChange={(e) => setSeriesInput(e.target.value)}
              />
              <input
                className="input"
                type="text"
                placeholder="Numéro / titre du chapitre (ex: Chapitre 45)"
                value={chapterInput}
                onChange={(e) => setChapterInput(e.target.value)}
              />
              <input
                className="input"
                type="file"
                multiple
                accept=".cbz,.zip,image/*"
                onChange={(e) => setSelectedFiles(Array.from(e.target.files || []))}
              />
              <button
                className="btn btn-secondary"
                type="submit"
                disabled={isTranslating || selectedFiles.length === 0}
              >
                <Upload size={18} />
                Traduire les fichiers ({selectedFiles.length})
              </button>
            </form>
          </div>
        </main>
      )}

      {/* TAB 2: MOBILE WEBTOON READER */}
      {tab === 'reader' && activeChapter && (
        <div className="reader-view">
          <div className={`reader-topbar ${showControls ? '' : 'hidden'}`}>
            <button className="btn btn-secondary" style={{ padding: '8px 12px' }} onClick={() => setTab('library')}>
              <ArrowLeft size={18} />
            </button>
            <div style={{ flex: 1, minWidth: 0 }}>
              <div style={{ fontWeight: 700, fontSize: '0.9rem', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                {activeChapter.series_title}
              </div>
              <div className="muted" style={{ fontSize: '0.75rem' }}>
                {activeChapter.chapter_title} • {activeChapter.page_count} planches
              </div>
            </div>
            <div className="pill-toggle">
              <button className={viewSide === 'fr' ? 'active' : ''} onClick={() => setViewSide('fr')}>
                FR
              </button>
              <button className={viewSide === 'orig' ? 'active' : ''} onClick={() => setViewSide('orig')}>
                VO
              </button>
            </div>
          </div>

          <div className="reader-pages" onClick={() => setShowControls((v) => !v)}>
            {Array.from({ length: activeChapter.page_count }).map((_, idx) => (
              <img
                key={`${activeChapter.id}-${viewSide}-${idx}`}
                className="reader-img"
                loading={idx < 3 ? 'eager' : 'lazy'}
                src={`${API}/chapters/${activeChapter.id}/page/${viewSide}/${idx}`}
                alt={`Page ${idx + 1}`}
              />
            ))}

            {/* End of chapter navigation */}
            <div style={{ padding: '28px 16px 90px', textAlign: 'center', width: '100%', background: '#0b0d12' }}>
              <p className="muted">Fin de {activeChapter.chapter_title}</p>
              <div className="row" style={{ justifyContent: 'center', marginTop: 12 }}>
                {activeChapter.prev_chapter_url && (
                  <button
                    className="btn btn-secondary"
                    onClick={(e) => {
                      e.stopPropagation()
                      setTab('translate')
                      startUrlTranslate(activeChapter.prev_chapter_url)
                    }}
                  >
                    <ChevronLeft size={18} />
                    Précédent
                  </button>
                )}
                {activeChapter.next_chapter_url && (
                  <button
                    className="btn btn-primary"
                    style={{ width: 'auto' }}
                    onClick={(e) => {
                      e.stopPropagation()
                      setTab('translate')
                      startUrlTranslate(activeChapter.next_chapter_url)
                    }}
                  >
                    Traduire le chapitre suivant
                    <ChevronRight size={18} />
                  </button>
                )}
              </div>
            </div>
          </div>

          <div className={`reader-bottombar ${showControls ? '' : 'hidden'}`}>
            <span className="muted" style={{ fontSize: '0.78rem' }}>
              {activeChapter.bubble_count} bulles traduites • Touche l'écran pour masquer
            </span>
            {activeChapter.source_url && (
              <button
                className="btn btn-secondary"
                style={{ padding: '7px 12px', fontSize: '0.8rem' }}
                onClick={() => {
                  setTab('translate')
                  startUrlTranslate(activeChapter.source_url, true)
                }}
              >
                Retraduire
              </button>
            )}
          </div>
        </div>
      )}

      {/* TAB 3: LIBRARY (GROUPED BY SERIES) */}
      {tab === 'library' && (() => {
        const extractChNum = (ch) => {
          const m = `${ch.chapter_title} ${ch.source_url || ''}`.match(/(?:chapter|chapitre|ch\.?|ep\.?|episode)[\s._-]*(\d+(?:\.\d+)?)/i)
          return m ? parseFloat(m[1]) : 999999
        }
        const grouped = chapters.reduce((acc, ch) => {
          const key = (ch.series_title || 'Webtoon').trim()
          if (!acc[key]) acc[key] = []
          acc[key].push(ch)
          return acc
        }, {})
        const seriesList = Object.entries(grouped).map(([title, list]) => ({
          title,
          chapters: [...list].sort((a, b) => extractChNum(a) - extractChNum(b)),
          latestAt: Math.max(...list.map((c) => c.created_at || 0)),
        })).sort((a, b) => b.latestAt - a.latestAt)

        const activeSeriesObj = selectedLibrarySeries
          ? seriesList.find((s) => s.title === selectedLibrarySeries)
          : null

        return (
          <main className="container">
            {activeSeriesObj ? (
              <>
                <div className="row" style={{ marginBottom: 14 }}>
                  <button
                    className="btn btn-secondary"
                    style={{ padding: '8px 12px' }}
                    onClick={() => setSelectedLibrarySeries(null)}
                  >
                    <ArrowLeft size={17} />
                  </button>
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <h2 className="card-title" style={{ fontSize: '1.05rem', margin: 0 }}>
                      {activeSeriesObj.title}
                    </h2>
                    <div className="muted" style={{ fontSize: '0.8rem' }}>
                      {activeSeriesObj.chapters.length} chapitres traduits
                    </div>
                  </div>
                </div>
                {activeSeriesObj.chapters.map((ch) => (
                  <div key={ch.id} className="card row" style={{ justifyContent: 'space-between' }}>
                    <div style={{ flex: 1, minWidth: 0, cursor: 'pointer' }} onClick={() => openChapter(ch)}>
                      <div style={{ fontWeight: 700, whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                        {ch.chapter_title}
                      </div>
                      <div className="muted" style={{ fontSize: '0.82rem', marginTop: 2 }}>
                        {ch.page_count} pages • {ch.bubble_count} bulles
                      </div>
                    </div>
                    <div className="row">
                      <button className="btn btn-primary" style={{ width: 'auto', padding: '8px 14px' }} onClick={() => openChapter(ch)}>
                        Lire
                      </button>
                      <button className="btn btn-danger" style={{ padding: '8px 10px' }} onClick={() => removeChapter(ch.id)}>
                        <Trash2 size={16} />
                      </button>
                    </div>
                  </div>
                ))}
              </>
            ) : (
              <>
                <h2 className="card-title" style={{ fontSize: '1.05rem', marginBottom: 14 }}>
                  <Library size={19} color="#818cf8" />
                  Mes Séries ({seriesList.length})
                </h2>
                {seriesList.length === 0 ? (
                  <div className="card">
                    <p className="muted" style={{ margin: 0 }}>
                      Aucun chapitre en cache pour l'instant. Lance une traduction depuis l'onglet Traduire !
                    </p>
                  </div>
                ) : (
                  seriesList.map((s) => (
                    <div
                      key={s.title}
                      className="card row"
                      style={{ justifyContent: 'space-between', cursor: 'pointer' }}
                      onClick={() => setSelectedLibrarySeries(s.title)}
                    >
                      <div style={{ flex: 1, minWidth: 0 }}>
                        <div style={{ fontWeight: 700, fontSize: '1rem', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                          {s.title}
                        </div>
                        <div className="muted" style={{ fontSize: '0.82rem', marginTop: 3 }}>
                          {s.chapters.length} chapitre{s.chapters.length > 1 ? 's' : ''} disponible{s.chapters.length > 1 ? 's' : ''}
                        </div>
                      </div>
                      <ChevronRight size={20} color="#9ca3af" />
                    </div>
                  ))
                )}
              </>
            )}
          </main>
        )
      })()}

      {/* TAB 4: SETTINGS & GLOSSARY */}
      {tab === 'settings' && (
        <main className="container">
          {savedNotice && (
            <div className="card" style={{ borderColor: 'var(--success)', background: 'rgba(16,185,129,0.12)' }}>
              <strong style={{ color: '#6ee7b7' }}>{savedNotice}</strong>
            </div>
          )}

          <div className="card">
            <h2 className="card-title">
              <Settings size={18} color="#818cf8" />
              Moteur de traduction IA
            </h2>
            <form className="col" onSubmit={handleSaveSettings}>
              <label className="muted">Fournisseur IA</label>
              <select
                className="select"
                value={settings.provider}
                onChange={(e) => setSettings({ ...settings, provider: e.target.value })}
              >
                <option value="gemini">Google Gemini API (Recommandé — Français naturel)</option>
                <option value="ollama">Ollama Local (RTX 2060 — 100% Hors-ligne)</option>
                <option value="openai">OpenAI / Compatible (Groq, DeepSeek, OpenRouter)</option>
                <option value="free">Gratuit sans clé (Qualité basique)</option>
              </select>

              {settings.provider === 'gemini' && (
                <>
                  <label className="muted">Clé API Gemini (aistudio.google.com)</label>
                  <input
                    className="input"
                    type="password"
                    placeholder="AIza..."
                    value={settings.gemini_api_key}
                    onChange={(e) => setSettings({ ...settings, gemini_api_key: e.target.value })}
                  />
                  <label className="muted">Modèle Gemini</label>
                  <input
                    className="input"
                    type="text"
                    value={settings.gemini_model}
                    onChange={(e) => setSettings({ ...settings, gemini_model: e.target.value })}
                  />
                </>
              )}

              {settings.provider === 'ollama' && (
                <>
                  <label className="muted">URL Ollama</label>
                  <input
                    className="input"
                    type="text"
                    value={settings.ollama_url}
                    onChange={(e) => setSettings({ ...settings, ollama_url: e.target.value })}
                  />
                  <label className="muted">Modèle Ollama (ex: qwen2.5:7b)</label>
                  <input
                    className="input"
                    type="text"
                    value={settings.ollama_model}
                    onChange={(e) => setSettings({ ...settings, ollama_model: e.target.value })}
                  />
                </>
              )}

              {settings.provider === 'openai' && (
                <>
                  <label className="muted">Base URL</label>
                  <input
                    className="input"
                    type="text"
                    value={settings.openai_base_url}
                    onChange={(e) => setSettings({ ...settings, openai_base_url: e.target.value })}
                  />
                  <label className="muted">Clé API</label>
                  <input
                    className="input"
                    type="password"
                    value={settings.openai_api_key}
                    onChange={(e) => setSettings({ ...settings, openai_api_key: e.target.value })}
                  />
                  <label className="muted">Modèle</label>
                  <input
                    className="input"
                    type="text"
                    value={settings.openai_model}
                    onChange={(e) => setSettings({ ...settings, openai_model: e.target.value })}
                  />
                </>
              )}

              <label className="muted">Taille de police ({settings.font_scale}x)</label>
              <input
                type="range"
                min="0.8"
                max="1.4"
                step="0.05"
                value={settings.font_scale}
                onChange={(e) => setSettings({ ...settings, font_scale: parseFloat(e.target.value) })}
              />

              <button className="btn btn-primary" type="submit">
                Enregistrer les réglages
              </button>
            </form>
          </div>

          <div className="card">
            <h2 className="card-title">
              <Languages size={18} color="#10b981" />
              Glossaire par série (noms & tutoiement)
            </h2>
            {glossaries.length > 0 && (
              <div className="row" style={{ flexWrap: 'wrap', marginBottom: 10 }}>
                {glossaries.map((g) => (
                  <button
                    key={g.slug}
                    className="btn btn-secondary"
                    style={{ padding: '6px 10px', fontSize: '0.8rem' }}
                    onClick={() => loadGlossaryIntoEditor(g)}
                  >
                    {g.series_title}
                  </button>
                ))}
              </div>
            )}
            <form className="col" onSubmit={handleSaveGlossary}>
              <input
                className="input"
                type="text"
                placeholder="Nom exact de la série"
                value={glossarySeries}
                onChange={(e) => setGlossarySeries(e.target.value)}
              />
              <input
                className="input"
                type="text"
                placeholder="Ton (ex: tutoiement entre amis, style action)"
                value={glossaryTone}
                onChange={(e) => setGlossaryTone(e.target.value)}
              />
              {glossaryTerms.map((t, i) => (
                <div className="row" key={i}>
                  <input
                    className="input"
                    placeholder="Anglais (ex: Hunter)"
                    value={t.en}
                    onChange={(e) => {
                      const next = [...glossaryTerms]
                      next[i].en = e.target.value
                      setGlossaryTerms(next)
                    }}
                  />
                  <input
                    className="input"
                    placeholder="Français (ex: Chasseur)"
                    value={t.fr}
                    onChange={(e) => {
                      const next = [...glossaryTerms]
                      next[i].fr = e.target.value
                      setGlossaryTerms(next)
                    }}
                  />
                </div>
              ))}
              <button
                type="button"
                className="btn btn-secondary"
                onClick={() => setGlossaryTerms([...glossaryTerms, { en: '', fr: '' }])}
              >
                <Plus size={16} /> Ajouter un terme
              </button>
              <button className="btn btn-primary" type="submit">
                Sauvegarder le glossaire
              </button>
            </form>
          </div>
        </main>
      )}

      {/* BOTTOM NAVIGATION (Hidden inside reader) */}
      {tab !== 'reader' && (
        <nav className="bottom-nav">
          <button className={`nav-item ${tab === 'translate' ? 'active' : ''}`} onClick={() => setTab('translate')}>
            <Sparkles size={20} />
            <span>Traduire</span>
          </button>
          <button
            className={`nav-item ${tab === 'reader' ? 'active' : ''}`}
            disabled={!activeChapter}
            onClick={() => activeChapter && setTab('reader')}
          >
            <BookOpen size={20} />
            <span>Lecteur</span>
          </button>
          <button className={`nav-item ${tab === 'library' ? 'active' : ''}`} onClick={() => setTab('library')}>
            <Library size={20} />
            <span>Bibliothèque</span>
          </button>
          <button className={`nav-item ${tab === 'settings' ? 'active' : ''}`} onClick={() => setTab('settings')}>
            <Settings size={20} />
            <span>Réglages</span>
          </button>
        </nav>
      )}
    </div>
  )
}
