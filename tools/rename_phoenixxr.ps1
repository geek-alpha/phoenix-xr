# PhoenixXR -> Phoenix XR: rewrite every visible name (package, prefs, log tags, protocol strings, docs)
$ErrorActionPreference = 'Stop'
$root = 'D:\AI\phoenix-xr'
$utf8 = New-Object System.Text.UTF8Encoding($false)

# ordered, case-sensitive pairs (a hashtable would merge PhoenixXR/phoenixxr and PXR-/pxr-)
$map = @(
  @('com.phoenixxr.app',      'com.phoenixxr.app'),
  @('com/phoenixxr/app',      'com/phoenixxr/app'),
  @('phoenixxr_native',       'phoenixxr_native'),
  @('phoenixxr.keystore',     'phoenixxr.keystore'),
  @('D:\AI\phoenix-xr', 'D:\AI\phoenix-xr'),
  @('phoenix-xr',       'phoenix-xr'),
  @('PhoenixXRGest',          'PhoenixXRGest'),
  @('PhoenixXR',              'PhoenixXR'),
  @('PXREYE',                'PXREYE'),
  @('PXR-',                  'PXR-'),
  @('__pxr',                 '__pxr'),
  @('pxrField',              'pxrField'),
  @('pxrGuide',              'pxrGuide'),
  @('pxrBack',               'pxrBack'),
  @('pxr_',                  'pxr_'),
  @('pxr-',                  'pxr-'),
  @('pxr.',                  'pxr.'),
  @('phoenixxr',              'phoenixxr')
)

# 1) move the java package dir first, so the sweep walks the new tree
$oldPkg = Join-Path $root 'app\src\main\java\com\phoenixxr'
$newPkg = Join-Path $root 'app\src\main\java\com\phoenixxr'
if ((Test-Path -LiteralPath $oldPkg) -and -not (Test-Path -LiteralPath $newPkg)) {
  Move-Item -LiteralPath $oldPkg -Destination $newPkg
  Write-Output "MOVED_DIR`tcom\phoenixxr -> com\phoenixxr"
} elseif (Test-Path -LiteralPath $newPkg) { Write-Output "SKIP_DIR`talready com\phoenixxr" }

# 2) collect text sources
$dirs = @((Join-Path $root 'app\src'), (Join-Path $root 'tools'), (Join-Path $root '.github'))
$files = @()
foreach ($d in $dirs) { if (Test-Path -LiteralPath $d) { $files += Get-ChildItem -LiteralPath $d -Recurse -File } }
foreach ($f in 'README.md', 'README_zh.md', 'settings.gradle', 'app\build.gradle') {
  $p = Join-Path $root $f
  if (Test-Path -LiteralPath $p) { $files += Get-Item -LiteralPath $p }
}
$exts = '.java', '.xml', '.html', '.md', '.gradle', '.yml', '.py', '.mjs', '.ps1', '.js', '.json', '.txt', '.properties'
$files = $files | Where-Object {
  $exts -contains $_.Extension.ToLower() -and
  $_.Name -notmatch '\.bak' -and
  $_.FullName -notmatch '\\(build|\.gradle)\\' -and
  $_.FullName -notmatch '\\assets\\mp\\'
}

# 3) rewrite
$total = 0
$touched = 0
foreach ($f in $files) {
  $text = [System.IO.File]::ReadAllText($f.FullName, $utf8)
  $orig = $text
  $hits = 0
  foreach ($pair in $map) {
    $k = $pair[0]; $v = $pair[1]
    if ($text.Contains($k)) {
      $hits += ([regex]::Matches($text, [regex]::Escape($k))).Count
      $text = $text.Replace($k, $v)
    }
  }
  if ($text -ne $orig) {
    [System.IO.File]::WriteAllText($f.FullName, $text, $utf8)
    $touched++
    $total += $hits
    Write-Output ("HIT`t{0}`t{1}" -f $hits, $f.FullName.Substring($root.Length + 1))
  }
}

# 4) the signing key is regenerated, the old one carries the old name inside
$oldKs = Join-Path $root 'app\phoenixxr.keystore'
if (Test-Path -LiteralPath $oldKs) { Remove-Item -LiteralPath $oldKs -Force; Write-Output "REMOVED`tapp\phoenixxr.keystore" }

Write-Output "TOTAL`t$total replacements in $touched files"
