param(
  [Parameter(Mandatory=$true)][string]$Name,   # same name passed to cap.ps1
  [switch]$All
)
$base = "E:\FlipAccounting-AI\docs\ui-audit\walkthrough-2026-11-18"
$path = "$base\dumps\$Name.xml"
if (-not (Test-Path $path)) { Write-Output "no dump for $Name"; exit }

$raw = Get-Content $path -Raw -Encoding UTF8
$density = 450; $scale = $density/160.0
$sb = New-Object System.Text.StringBuilder

function Unescape([string]$s) {
  if (-not $s) { return "" }
  $s = $s -replace '&quot;', '"'
  $s = $s -replace '&amp;', '&'
  $s = $s -replace '&lt;', '<'
  $s = $s -replace '&gt;', '>'
  $s = $s -replace '&apos;', "'"
  return $s
}
function Short([string]$s, [int]$n) {
  if (-not $s) { return "" }
  $t = $s -replace '[\r\n\t]+', ' '
  if ($t.Length -gt $n) { $t = $t.Substring(0,$n) + "..." }
  return $t
}

[void]$sb.AppendLine("=== dump summary: $Name (density $density, dp = px/$scale) ===")

$pat = '<node\s+index="[^"]*"\s+text="([^"]*)"\s+resource-id="([^"]*)"\s+class="([^"]*)"[^>]*?content-desc="([^"]*)"(?=[^>]*?clickable="(\w+)")[^>]*?scrollable="(\w+)"[^>]*?bounds="(\[\d+,\d+\]\[\d+,\d+\])"'
$nodes = [regex]::Matches($raw, $pat)
foreach ($m in $nodes) {
  $txt   = Short (Unescape $m.Groups[1].Value) 64
  $resId = $m.Groups[2].Value
  if ($resId) { $resId = $resId.Split('/')[-1] }
  $cls   = $m.Groups[3].Value
  if ($cls) { $cls = $cls.Split('.')[-1] }
  $desc  = Short (Unescape $m.Groups[4].Value) 40
  $click = ($m.Groups[5].Value -eq 'true')
  $scroll = ($m.Groups[6].Value -eq 'true')
  $bstr  = $m.Groups[7].Value

  $x1=0;$y1=0;$x2=0;$y2=0
  if ($bstr -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
    $x1=[int]$Matches[1]; $y1=[int]$Matches[2]; $x2=[int]$Matches[3]; $y2=[int]$Matches[4]
  }
  $cx = [int](($x1+$x2)/2); $cy = [int](($y1+$y2)/2)
  $wpx = $x2-$x1; $hpx = $y2-$y1
  $wdp = [math]::Round($wpx/$scale); $hdp = [math]::Round($hpx/$scale)

  $show = $click -or $txt -or $desc -or $scroll -or $All.IsPresent
  if (-not $show) { continue }

  $flag = ""
  if ($click -and (($wpx/$scale) -lt 48 -or ($hpx/$scale) -lt 48)) { $flag = "  <-- SMALL-TAP(<48dp)" }
  $scrollF = ""
  if ($scroll) { $scrollF = " scroll" }

  $line = ("{0,-30} {1,4}x{2,-4}dp @{3,4},{4,-4} click={5,-5}{6} id={7,-30} text='{8}' desc='{9}'{10}" -f `
    $cls, $wdp, $hdp, $cx, $cy, ($click.ToString().ToLower()), $scrollF, $resId, $txt, $desc, $flag)
  [void]$sb.AppendLine($line)
}

$outDir = "$base\summaries"
if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Force -Path $outDir | Out-Null }
$out = "$outDir\$Name.txt"
$sb.ToString() | Out-File -FilePath $out -Encoding UTF8
Write-Output ("summary {0}: {1} nodes -> {2}" -f $Name, $nodes.Count, $out)
