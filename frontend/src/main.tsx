import { useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { Activity, ArrowDown, ArrowLeft, ArrowUpRight, Bookmark, ChevronLeft, ChevronRight, CircleHelp, ExternalLink, LayoutDashboard, ListFilter, Radar, Search, Settings2, Wallet, Zap } from 'lucide-react'
import './style.css'

type Evidence = {model:string; events:number; expires_at:string; distribution?:Record<string,number>;  probability: number; interval: number[]; source: string; url: string; observed_at: string; sample_size: number; methodology: string; supporting: string[]; opposing: string[] }
type Candidate = {quantity:number; conservative_edge:number; side: string; ask: number; probability: number; edge: number; spread: number; fee: number; break_even: number; expected_value: number; max_profit: number; max_loss: number; return: number}
type Signal = { action: string; reason: string; preferred: boolean; market_probability: number | null; forecast: Evidence | null; candidates: Candidate[] }
type Market = { ticker: string; title: string; category: string; event_ticker: string; yes_bid: number | null; yes_ask: number | null; no_bid: number | null; no_ask: number | null; last_price: number | null; volume: number; liquidity: number | null; close_time: string; expiration_time: string; observed_at: string; rules_primary: string; rules_secondary: string; result: string; link: string | null; signal: Signal }
type Book = { bids: { yes: number[][]; no: number[][] }; observed_at: string }
type Detail = Market & { book: Book | null; event: {title: string} | null; history: {end_period_ts: number; price: {close_dollars?: string; close?: number}}[] | null; rules_hash: string }
type Listing = { rows: Market[]; total: number; market_count: number; categories: string[]; complete: boolean; limited?: boolean; updated_at: string | null; error: string | null; demo: boolean }
type Config = {budget:number; min_probability: number; min_edge: number; preferred_days: number; max_spread: number; min_liquidity: number; scan_seconds: number; notifications: boolean}

const nav = [
  ['Overview', '/', LayoutDashboard], ['Opportunity scanner', '/scanner', Radar], ['Watchlist', '/watchlist', Bookmark],
  ['Settings', '/settings', Settings2],
] as const
const descriptions: Record<string,string> = {
  '/': 'Track Kalshi markets, independent forecasts, and buying scenarios.',
  '/scanner': 'Find contracts that meet your probability, pricing, and liquidity thresholds.',
  '/watchlist': 'Follow the contracts you want to revisit.',
  '/settings': 'Adjust the scanner, refresh interval, and in-app alerts.',
}
const money = (n: number | null | undefined) => n == null ? '—' : new Intl.NumberFormat('en-US',{style:'currency',currency:'USD'}).format(n)
const pct = (n: number | null | undefined) => n == null ? '—' : (n*100).toFixed(1).replace(/\.0$/, '')+'%'
const quote = (n: number | null | undefined) => n == null || n <= 0 || n >= 1 ? '—' : (n*100).toFixed(2).replace(/\.?0+$/, '')+'¢'
const whole = (n: number) => Intl.NumberFormat('en-US',{notation:'compact',maximumFractionDigits:1}).format(n)
const date = (s: string | null | undefined) => s && Number.isFinite(Date.parse(s)) ? new Date(s).toLocaleString() : 'Unavailable'

async function api<T>(path: string, options?: RequestInit): Promise<T> {
  const response = await fetch('/api' + path, options)
  if (!response.ok) {
    const body = await response.json().catch(() => null)
    throw Error(typeof body?.detail === 'string' ? body.detail : 'Request failed')
  }
  return response.json()
}
const put = (body: unknown): RequestInit => ({method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)})
function go(path: string) { history.pushState(null,'',path); window.dispatchEvent(new PopStateEvent('popstate')); window.scrollTo(0,0) }
function Link({to,children,className,current}:{to:string;children:React.ReactNode;className?:string;current?:boolean}) {
  return <a className={className} href={to} aria-current={current?'page':undefined} onClick={e=>{if(!e.ctrlKey&&!e.metaKey&&!e.shiftKey&&!e.altKey&&e.button===0){e.preventDefault();go(to)}}}>{children}</a>
}
function useData<T>(path: string, period=0) {
  const [state,setState]=useState<{key:string;data?:T;error?:string}>({key:''})
  const [version,refresh]=useState(0)
  useEffect(()=>{
    let active=true
    const load=()=>api<T>(path).then(data=>{if(active)setState({key:path,data})}).catch(e=>{if(active)setState(s=>({key:path,data:s.key===path?s.data:undefined,error:e.message}))})
    void load()
    const timer=period ? window.setInterval(load,period) : undefined
    return ()=>{active=false;window.clearInterval(timer)}
  },[path,period,version])
  return {...(state.key===path?state:{}),reload:()=>refresh(v=>v+1)}
}
function Stat({label,value,sub,Icon}:{label:string;value:string;sub:string;Icon:typeof Wallet}) {
  return <div className="stat"><div className="stat-top">{label}<span className="stat-icon"><Icon size={17}/></span></div><strong>{value}</strong><div className="muted small">{sub}</div></div>
}
function Empty({children}:{children:React.ReactNode}) {return <div className="empty"><Radar size={25}/><div>{children}</div></div>}
const themes = {graphite:'Graphite', midnight:'Midnight blue', forest:'Deep forest'} as const
type Theme = keyof typeof themes
function App(){
  const [cash,setCash]=useState(() => {
    const saved = Number(localStorage.getItem('marketedge.cash') ?? '1000')
    return Number.isFinite(saved)&&saved>=0 ? saved : 1000
  })
  const saveCash=(amount:number)=>{setCash(amount);localStorage.setItem('marketedge.cash',String(amount))}
  const [theme,setTheme]=useState<Theme>(()=> {
    const stored = localStorage.getItem('marketedge.theme')
    return stored && Object.hasOwn(themes,stored) ? stored as Theme : 'graphite'
  })
  useEffect(()=>{document.documentElement.dataset.theme=theme;localStorage.setItem('marketedge.theme',theme)},[theme])
  const [path,setPath]=useState(location.pathname)
  useEffect(()=>{const change=()=>setPath(location.pathname);window.addEventListener('popstate',change);return ()=>window.removeEventListener('popstate',change)},[])
  const feed=useData<Listing>('/markets?limit=1',15000)
  const config=useData<Config>('/settings',20000)
  const alerts=useData<Listing>('/markets?view=signals&limit=1',30000)
  const title=nav.find(item=>item[1]===path)?.[0] ?? 'Market details'
  const isDetail=path.startsWith('/market/')
  return <div className="shell">
    <aside className="sidebar"><Link className="brand" to="/"><span className="brand-mark"><Activity size={22}/></span><span>Market<span>Edge</span><small>MARKET INTELLIGENCE</small></span></Link>
      <nav aria-label="Main navigation">{nav.map(([name,to,Icon])=><Link key={to} to={to} current={path===to} className={path===to?'nav active':'nav'}><Icon size={18}/><span className="nav-desktop">{name}</span><span className="nav-mobile">{to==='/scanner'?'Scanner':name}</span></Link>)}</nav>
      <div className="side-bottom"><span className="side-mode"><span className="dot"/> Trade planning</span><small>Kalshi market data</small></div>
    </aside>
    <div className="workspace"><header className="topbar"><span><span className="muted">Workspace</span><ChevronRight size={13}/>{title}</span><span className={'feed '+(feed.data?.error?'bad':'')}><span className="dot"/>{feed.data?.demo?'Fixture mode':feed.data?.error?'Feed unavailable':(feed.data?.market_count||feed.data?.complete)?'Kalshi connected':'Connecting'}</span></header>
      <main>
        {feed.data?.demo && <div className="notice">Fixture mode · Synthetic contracts and prices for development</div>}
        {config.data?.notifications && !!alerts.data?.total && <div className="notice" role="status">{alerts.data.total} qualifying opportunities · <Link to="/scanner">Open scanner</Link></div>}
        {!isDetail&&<div className="page-heading"><div><h1>{path==='/'?'Market overview':title}</h1><p>{descriptions[path]}</p></div>{path==='/'&&<Link className="primary" to="/scanner"><Radar size={16}/> Open scanner <ArrowUpRight size={16}/></Link>}</div>}
        {isDetail?<MarketDetail key={path} ticker={decodeURIComponent(path.slice(8))} cash={cash}/>:path==='/settings'?<Preferences theme={theme} onTheme={setTheme} cash={cash} onCash={saveCash}/>:<Markets key={path} cash={cash} view={path==='/scanner'?'signals':path==='/watchlist'?'watch':'all'}/>}
      </main>
    </div>
  </div>
}
function Markets({view,cash}:{view:'all'|'signals'|'watch';cash:number}){
  const [query,setQuery]=useState('')
  const [category,setCategory]=useState('')
  const [page,setPage]=useState(1)
  const listing=useData<Listing>('/markets?'+new URLSearchParams({view,q:query,category,page:String(page)}),15000)
  const scanner=useData<Listing>('/markets?view=signals&limit=1',30000)
  const data=listing.data
  const pages=Math.max(1,Math.ceil((data?.total??0)/15))
  return <>
    {view==='all'&&<div className="stats market-stats">
      <Stat Icon={Activity} label="Open markets" value={data?.updated_at || data?.market_count ? data.market_count.toLocaleString():'—'} sub="Closing within 7 days · Crypto excluded"/>
      <Stat Icon={Zap} label="Qualifying signals" value={scanner.data?.updated_at?String(scanner.data.total):'—'} sub="Meet your screening thresholds"/>
      <Stat Icon={Wallet} label="Planning cash" value={money(cash)} sub="Editable in Settings"/>
    </div>}
    {view==='signals'&&<Accuracy/>}
    <section className="panel market-panel">
      <div className="panel-heading"><div><h2>{view==='all'?'Market explorer':view==='signals'?'Ranked opportunities':'Saved markets'}</h2><p>{view==='signals'?'Ranked by lower-bound net edge, then position EV.':'Browse contract prices and inspect the evidence behind each signal.'}</p></div><span className="pill"><Activity size={13}/> {data?.complete?'Scan complete':data?.limited?'Partial catalog':data?.error?'Scan interrupted':'Scanning'}</span></div>
      <div className="filters"><label className="search"><Search size={17}/><input aria-label="Search markets" placeholder="Search markets or tickers…" value={query} onChange={e=>{setQuery(e.target.value);setPage(1)}}/></label>
        <label className="select"><ListFilter size={16}/><select aria-label="Category" value={category} onChange={e=>{setCategory(e.target.value);setPage(1)}}><option value="">All categories</option>{data?.categories.map(c=><option key={c}>{c}</option>)}</select></label>
      </div>
      {(listing.error||data?.error)&&<div className="inline-error" role="status">{listing.error||data?.error}{data?.rows.length?' Showing the latest available snapshot.':''}</div>}
      <div className="table-wrap"><table><thead><tr><th>Market</th><th>YES ask</th><th>NO ask</th><th>Independent YES</th><th>Volume <ArrowDown size={12}/></th><th>Signal</th><th><span className="sr-only">Details</span></th></tr></thead>
        <tbody>{data?.rows.map(row=><tr key={row.ticker}><td><Link to={'/market/'+encodeURIComponent(row.ticker)}>{row.title}</Link><small>{row.category ? row.category+' · ' : ''}{row.ticker}</small></td><td className="yes">{quote(row.yes_ask)}</td><td className="no">{quote(row.no_ask)}</td><td>{pct(row.signal.forecast?.probability)}</td><td>{whole(row.volume)}</td><td><span className={'signal '+row.signal.action.toLowerCase()}>{row.signal.action}</span></td><td><Link to={'/market/'+encodeURIComponent(row.ticker)}><ChevronRight size={17}/></Link></td></tr>)}</tbody>
      </table></div>
      {!data?.rows.length&&<Empty>{data?.error?'Market data is currently unavailable.':!data?.complete&&!data?.limited?'Waiting for the market feed.':view==='signals'?'No contracts meet the screening thresholds.':view==='watch'?'Your watchlist is empty.':'No markets match your filters.'}</Empty>}
      <div className="table-footer"><span>{data?.total.toLocaleString() ?? '—'} markets {data?.updated_at?'· '+date(data.updated_at):''}</span><div><button aria-label="Previous page" disabled={page<=1} onClick={()=>setPage(p=>p-1)}><ChevronLeft size={15}/></button> <span>{page} / {pages}</span> <button aria-label="Next page" disabled={page>=pages} onClick={()=>setPage(p=>p+1)}><ChevronRight size={15}/></button></div></div>
    </section>
    <div className="footnote"><CircleHelp size={16}/> YES and NO asks show offered purchase prices. Independent probabilities appear when settlement evidence is available.</div>
  </>
}

function Plot({values,label}:{values:number[];label:string}) {
  if(values.length<2) return <Empty>More observations are needed to chart {label.toLowerCase()}.</Empty>
  const min=Math.min(...values), max=Math.max(...values)
  const points=values.map((n,i)=>[12+i/(values.length-1)*576, max===min?84:151-(n-min)/(max-min)*136])
  const line=points.map(p=>p.join(',')).join(' ')
  return <svg className="plot" viewBox="0 0 600 168" role="img" aria-label={label}>
    <defs><linearGradient id="chart-fill" x2="0" y2="1"><stop stopColor="#d3fa76" stopOpacity=".24"/><stop offset="1" stopColor="#d3fa76" stopOpacity="0"/></linearGradient></defs>
    {[20,63,106,150].map(y=><line key={y} x1="12" y1={y} x2="588" y2={y} stroke="#2a2b2e" strokeDasharray="4 4"/>)}
    <polygon points={'12,162 '+line+' 588,162'} fill="url(#chart-fill)"/><polyline points={line} fill="none" stroke="#d3fa76" strokeWidth="2"/>
  </svg>
}
function paperQuote(book: Book | null,side:'yes'|'no',qty:number) {
  if(!book||!Number.isInteger(qty)||qty<1||qty>10000)return null
  let open=qty, premium=0, fee=0
  for(const [bid, depth] of book.bids[side==='yes'?'no':'yes']){
    const price=Math.round((1-bid)*10000), take=Math.min(open,Math.floor(depth))
    premium+=price*take
    fee+=Math.ceil(7*price*(10000-price)*take/100000000)
    open-=take
    if(!open)return {cost:premium/10000+fee/100,fee:fee/100,avg:premium/10000/qty}
  }
  return null
}
function MarketDetail({ticker,cash}:{ticker:string;cash:number}){
  const result=useData<Detail>('/markets/'+encodeURIComponent(ticker),20000)
  const watch=useData<string[]>('/watchlist')
  const [side,setSide]=useState<'yes'|'no'>('yes')
  const [qty,setQty]=useState(10)
  const [notice,setNotice]=useState('')
  const row=result.data
  const marked=watch.data?.includes(ticker)??false
  if(!row)return <><Link className="back" to="/"><ArrowLeft size={15}/> Market explorer</Link><Empty>{result.error || 'Loading contract…'}</Empty></>
  const calc=paperQuote(row.book,side,qty)
  const evidence=row.signal.forecast
  const points=(row.history??[]).map(c=>c.price?.close_dollars!=null?Number(c.price.close_dollars):c.price?.close!=null?c.price.close/100:NaN).filter(n=>Number.isFinite(n)&&n>=0&&n<=1)
  let lower=0, upper=10000
  while(lower<upper){
    const trial=Math.ceil((lower+upper)/2)
    const estimate=paperQuote(row.book,side,trial)
    if(estimate&&estimate.cost<=cash+1e-9)lower=trial
    else upper=trial-1
  }
  const fits=calc!=null&&calc.cost<=cash+1e-9
  return <>
    <Link className="back" to="/"><ArrowLeft size={15}/> Market explorer</Link>
    <div className="page-heading"><div><div className="muted small">{row.category || row.event?.title} · {row.ticker}</div><h1>{row.title}</h1><p>Closes {date(row.close_time)} · Expires {date(row.expiration_time)}</p></div>
      <button onClick={async()=>{try{await api('/watchlist/'+encodeURIComponent(ticker)+'?enabled='+!marked,{method:'PUT'});watch.reload()}catch(e){setNotice((e as Error).message)}}}><Bookmark size={16} fill={marked?'currentColor':'none'}/>{marked?'Saved':'Watch'}</button></div>
    <div className="stats">
      <Stat Icon={Activity} label="YES bid / ask" value={quote(row.yes_bid)+' / '+quote(row.yes_ask)} sub={'Midpoint '+pct(row.signal.market_probability)}/>
      <Stat Icon={Activity} label="NO bid / ask" value={quote(row.no_bid)+' / '+quote(row.no_ask)} sub={'Last YES trade '+quote(row.last_price)}/>
      <Stat Icon={Zap} label="Independent YES" value={pct(evidence?.probability)} sub={evidence?'Sampling range '+evidence.interval.map(pct).join(' to '):'Insufficient contract evidence'}/>
      <Stat Icon={Radar} label="Signal" value={row.signal.action} sub={row.signal.preferred?'Within closing window':'Outside closing window'}/>
    </div>
    <div className="detail-grid">
      <section className="panel pad"><h2>Price history</h2><p className="muted small">Hourly YES closes · up to seven days</p><Plot values={points} label="YES price"/><p className="small muted">Volume {whole(row.volume)} · Liquidity {money(row.liquidity)} · Quote {date(row.observed_at)}</p></section>
      <section className="panel pad"><h2>Trade calculator</h2><p className="muted">Planning cash {money(cash)} · <Link className="external" to="/settings">Edit cash</Link></p><div className="toggle"><button type="button" className={side==='yes'?'chosen':''} onClick={()=>setSide('yes')}>Buy YES</button><button type="button" className={side==='no'?'chosen':''} onClick={()=>setSide('no')}>Buy NO</button></div>
      <label className="field">Contracts<input type="number" required min="1" max="10000" step="1" value={qty||''} onChange={e=>setQty(Number(e.target.value))}/></label>
      <dl>{[['Average execution price',quote(calc?.avg)],['Estimated fees',money(calc?.fee)],['Break-even probability',pct(calc?calc.cost/qty:null)],['Expected value',money(calc&&evidence?qty*(side==='yes'?evidence.probability:1-evidence.probability)-calc.cost:null)],['Maximum profit',money(calc?qty-calc.cost:null)],['Maximum loss',money(calc?.cost)],['Cash kept aside',money(fits?Math.max(0,cash-calc.cost):null)],['Balance if contract loses',money(fits?Math.max(0,cash-calc.cost):null)],['Balance if contract wins',money(fits?Math.max(0,cash-calc.cost)+qty:null)],['Maximum return',pct(calc?(qty-calc.cost)/calc.cost:null)]].map(([name,value])=><div key={name}><dt>{name}</dt><dd>{value}</dd></div>)}</dl>
      <button type="button" disabled={!lower} onClick={()=>setQty(lower)}>Use maximum affordable quantity{lower?' ('+lower.toLocaleString()+')':''}</button>
      {!calc&&<p className="small muted">Insufficient executable depth at this quantity.</p>}{calc&&!fits&&<p role="status">This quantity exceeds your planning cash.</p>}{notice&&<p role="status">{notice}</p>}
      </section>
      <section className="panel pad"><h2>Signal evidence</h2><p>{row.signal.reason}</p>
      {evidence&&<><p>{evidence.model} · {evidence.events || 0} scored events · expires {date(evidence.expires_at)}</p>
      {evidence.distribution&&<details><summary>Raw settlement scenarios before calibration</summary><dl>{Object.entries(evidence.distribution).map(([k,v])=><div key={k}><dt>{k}</dt><dd>{pct(v)}</dd></div>)}</dl></details>}
      <p>{evidence.methodology} · {evidence.sample_size} comparable cases</p><p>Supporting evidence</p><ul>{evidence.supporting.map((item,i)=><li key={i}>{item}</li>)}</ul><p>Opposing evidence</p><ul>{evidence.opposing.map((item,i)=><li key={i}>{item}</li>)}</ul><p><a href={evidence.url} target="_blank" rel="noreferrer">{evidence.source}</a> · {date(evidence.observed_at)}</p></>}
      {row.signal.candidates.map(c=><p key={c.side}>{c.side.toUpperCase()} · {c.quantity} contracts · {pct(c.edge)} net edge · {pct(c.conservative_edge)} stressed edge · {pct(c.spread)} spread · {pct(c.break_even)} break-even · {money(c.expected_value)} total position EV</p>)}
      <h3>Settlement rules</h3><p>{row.rules_primary||'Unavailable'}</p>{row.rules_secondary&&<p>{row.rules_secondary}</p>}{row.result&&<p>Outcome: {row.result.toUpperCase()}</p>}{row.link&&<a className="external" href={row.link} target="_blank" rel="noreferrer">Open on Kalshi <ExternalLink size={14}/></a>}
      </section>
      <section className="panel pad"><h2>Order book depth</h2><p className="small muted">{date(row.book?.observed_at)} · Asks derive from opposing bids.</p>{row.book ? <div className="books">{(['yes','no'] as const).map(s=><div key={s}><h3>{s.toUpperCase()} bids</h3><dl>{row.book?.bids[s].slice(0,8).map(([price,depth],i)=><div key={i}><dt>{quote(price)}</dt><dd>{depth.toLocaleString()}</dd></div>)}</dl></div>)}</div>:<Empty>Order book unavailable.</Empty>}</section>
    </div>
  </>
}
type SourceKey = 'fred' | 'bls' | 'eia'
type CredentialStatus = 'saved' | 'environment' | 'missing'
type SourceSample = {observed_at:string; observations:{period:string;value:string|number|null}[]}
function ApiConnections(){
  const status = useData<Partial<Record<SourceKey,CredentialStatus>>>('/source-credentials')
  const [source,setSource]=useState<SourceKey>('fred')
  const [secret,setSecret]=useState('')
  const [notice,setNotice]=useState('')
  const [sample,setSample]=useState<SourceSample>()
  const [busy,setBusy]=useState(false)
  if(!status.data)return <p className="muted">{status.error||'Loading API connections…'}</p>
  if(!Object.keys(status.data??{}).length)return <p className="muted">API credentials are available on a connected live server.</p>
  async function run(action:'save'|'remove'|'test'){
    setBusy(true);setNotice('');setSample(undefined)
    try {
      if(action==='test'){
        const result = await api<SourceSample>('/sources/'+source+'/sample')
        setSample(result)
        setNotice('Connection verified.')
      }else{
        await api('/source-credentials/'+source,put({key:action==='save'?secret.trim():null}))
        setSecret('');status.reload();setNotice(action==='save'?'API key saved.':'Saved API key removed.')
      }
    }catch(error){setNotice((error as Error).message)}finally{setBusy(false)}
  }
  const state=status.data?.[source]
  return <div className="api-settings">
    <label className="field">Provider<select value={source} disabled={busy} onChange={event=>{
      setSource(event.target.value as SourceKey);setSecret('');setNotice('');setSample(undefined)
    }}><option value="fred">FRED</option><option value="bls">BLS</option><option value="eia">EIA</option></select></label>
    <p className="muted small">{state==='saved'?'Encrypted key saved on server':state==='environment'?'Using a server environment key':source==='bls'?'Public access available':'API key required'}</p>
    <form onSubmit={event=>{event.preventDefault();void run('save')}}>
      <label className="field">API key<input type="password" autoComplete="new-password" maxLength={256}
        value={secret} onChange={event=>setSecret(event.target.value)} disabled={busy}/></label>
      <div className="action-row">
        <button className="primary" disabled={!secret.trim()||busy}>Save key</button>
        <button type="button" disabled={busy} onClick={()=>void run('test')}>Test connection</button>
        {state==='saved'&&<button type="button" disabled={busy} onClick={()=>void run('remove')}>Remove saved key</button>}
      </div>
    </form>
    {notice&&<p role="status">{notice}</p>}
    {sample&&<><p className="muted small">Retrieved {date(sample.observed_at)}</p><dl>
      {sample.observations.slice(0,3).map((row,index)=><div key={index}><dt>{row.period}</dt><dd>{row.value??'—'}</dd></div>)}
    </dl></>}
  </div>
}
function Preferences({theme,onTheme,cash,onCash}:{theme:Theme;onTheme:(theme:Theme)=>void;cash:number;onCash:(amount:number)=>void}){
  const {data,error}=useData<Config>('/settings')
  const sources=useData<Record<string,{name:string;url:string;method:string}>>('/sources')
  const [cashInput,setCashInput]=useState(String(cash))
  const [cashNotice,setCashNotice]=useState('')
  const [config,setConfig]=useState<Config>()
  const [notice,setNotice]=useState('')
  useEffect(()=>{if(data)setConfig(data)},[data])
  if(!config)return <Empty>{error||'Loading settings…'}</Empty>
  const fields = [
    ['min_probability','Minimum independent win probability (%)',100,50,100], ['min_edge','Minimum net edge (percentage points)',100,0,100],
    ['budget','Screening budget ($)',1,1,10000], ['preferred_days','Maximum days to close',1,1,7], ['max_spread','Maximum spread (percentage points)',100,0,100],
    ['min_liquidity','Minimum market liquidity ($)',1,0,1e9], ['scan_seconds','Refresh interval (seconds)',1,30,3600],
  ] as const
  return <div className="detail-grid"><section className="panel pad"><h2>Appearance</h2><label className="field">Dark theme<select value={theme} onChange={e=>onTheme(e.target.value as Theme)}>{Object.entries(themes).map(([id,label])=><option key={id} value={id}>{label}</option>)}</select></label><form onSubmit={e=>{
    e.preventDefault();const amount=Number(cashInput)
    if(!cashInput.trim()||!Number.isFinite(amount)||amount<0||amount>1000000)return
    onCash(Math.round(amount*100)/100);setCashNotice('Planning cash updated.')
  }}><h3>Planning cash</h3><label className="field">Available cash (USD)<input type="number" min="0" max="1000000" step=".01"
    value={cashInput} required onChange={e=>{setCashInput(e.target.value);setCashNotice('')}}/></label>
    <div className="action-row"><button className="primary">Save cash amount</button></div>
    {cashNotice&&<p role="status">{cashNotice}</p>}</form></section><section className="panel pad"><h2>API connections</h2><ApiConnections/></section><form className="panel pad" onSubmit={async e=>{e.preventDefault();try{await api('/settings',put(config));setNotice('Settings saved.')}catch(err){setNotice((err as Error).message)}}}>
    <h2>Scanner thresholds</h2>{fields.map(([key,label,scale,min,max])=><label key={key} className="field">{label}<input type="number" min={min} max={max} step={scale===100?.1:1} value={Number((config[key]*scale).toFixed(3))} required onChange={e=>setConfig({...config,[key]:Number(e.target.value)/scale})}/></label>)}
    <label className="check"><input type="checkbox" checked={config.notifications} onChange={e=>setConfig({...config,notifications:e.target.checked})}/> Show qualifying opportunities in the app</label>
    <button className="primary">Save settings</button>{notice&&<p role="status">{notice}</p>}
  </form><section className="panel pad"><h2>Independent data sources</h2><p className="muted">Signals require reviewed evidence bound to the exact market rules.</p><dl>{Object.values(sources.data??{}).map(s=><div key={s.name}><dt><a href={s.url} target="_blank" rel="noreferrer">{s.name}</a></dt><dd>{s.method}</dd></div>)}</dl></section></div>
}
type Score = {model:string; category:string; events:number; contracts:number; brier:number; market_brier:number; paused:boolean; recent_gap:number; margin:number|null}
function Accuracy(){
  const {data,error}=useData<{scores:Score[]; issues:Record<string,string>; forecasts:number}>('/accuracy',60000)
  return <section className="panel pad">
    <h2>Forecast accuracy</h2>
    <p className="muted">{error || (data ? data.forecasts+' cached forecasts · Includes passes. Lower Brier scores are better. Each event gets equal weight.' : 'Loading scores…')}</p>
    {data?.scores.length===0&&<p>Waiting for matched forecasts and binary settlements.</p>}
    {!!data?.scores.length&&<div className="table-wrap"><table>
      <thead><tr>{['Model','Category','Events','Contracts','Brier','Market','Recent gap ± approximate margin','Status'].map(h=><th key={h}>{h}</th>)}</tr></thead>
      <tbody>{data.scores.map(r=><tr key={r.model+r.category}><td>{r.model}</td><td>{r.category}</td><td>{r.events}</td><td>{r.contracts}</td><td>{r.brier.toFixed(3)}</td><td>{r.market_brier.toFixed(3)}</td><td>{r.recent_gap.toFixed(3)} ± {r.margin?.toFixed(3)??'—'}</td><td>{r.paused?'Paused':r.events<30?'Learning':'Monitoring'}</td></tr>)}</tbody>
    </table></div>}
    {data&&Object.keys(data.issues).length>0&&<details><summary>Unavailable forecasts ({Object.keys(data.issues).length})</summary>{Object.entries(data.issues).map(([t,msg])=><p key={t}>{t} · {msg}</p>)}</details>}
  </section>
}
createRoot(document.getElementById('root')!).render(<App/>)
