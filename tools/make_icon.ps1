$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$out = 'D:\AI\phoenix-xr\app\src\main\res'
$S = 1024

function New-Feather {
    param($g, $path, $ax, $ay, $tx, $ty, $bulge, $brush)
    $dx = $tx - $ax; $dy = $ty - $ay
    $len = [Math]::Sqrt($dx * $dx + $dy * $dy)
    $nx = -$dy / $len; $ny = $dx / $len
    $p = New-Object System.Drawing.Drawing2D.GraphicsPath
    $c1x = $ax + $dx * 0.30 + $nx * $bulge; $c1y = $ay + $dy * 0.30 + $ny * $bulge
    $c2x = $ax + $dx * 0.72 + $nx * $bulge * 0.75; $c2y = $ay + $dy * 0.72 + $ny * $bulge * 0.75
    $c3x = $ax + $dx * 0.72 - $nx * $bulge * 0.55; $c3y = $ay + $dy * 0.72 - $ny * $bulge * 0.55
    $c4x = $ax + $dx * 0.30 - $nx * $bulge * 0.30; $c4y = $ay + $dy * 0.30 - $ny * $bulge * 0.30
    $p.AddBezier($ax, $ay, $c1x, $c1y, $c2x, $c2y, $tx, $ty)
    $p.AddBezier($tx, $ty, $c3x, $c3y, $c4x, $c4y, $ax, $ay)
    $p.CloseFigure()
    $g.FillPath($brush, $p)
    $p.Dispose()
}

function New-Grad {
    param($rect, $c1, $c2)
    $b = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rect, $c1, $c2, 60.0)
    return $b
}

function Draw-Phoenix {
    param($g, $scale)
    $g.ResetTransform()
    $g.TranslateTransform($S / 2, $S / 2)
    $g.ScaleTransform($scale, $scale)
    $g.TranslateTransform(-$S / 2, -$S / 2)

    $rect = New-Object System.Drawing.Rectangle(0, 0, $S, $S)
    $deep  = [System.Drawing.Color]::FromArgb(255, 0xC4, 0x3A, 0x06)
    $mid   = [System.Drawing.Color]::FromArgb(255, 0xFF, 0x7A, 0x18)
    $hot   = [System.Drawing.Color]::FromArgb(255, 0xFF, 0xB3, 0x3D)
    $pale  = [System.Drawing.Color]::FromArgb(255, 0xFF, 0xEE, 0xC2)

    # outer wing feathers (darker, sweep widest)
    $gB = New-Grad $rect $deep $hot
    New-Feather $g $null 508 650 160 340 74 $gB
    New-Feather $g $null 516 650 864 340 74 $gB
    $gB.Dispose()

    # mid wing feathers
    $gB = New-Grad $rect $mid $pale
    New-Feather $g $null 512 635 258 215 48 $gB
    New-Feather $g $null 512 635 766 215 48 $gB
    $gB.Dispose()

    # inner wing feathers (brightest, closest to head)
    $gB = New-Grad $rect $hot $pale
    New-Feather $g $null 512 620 392 152 32 $gB
    New-Feather $g $null 512 620 632 152 32 $gB
    $gB.Dispose()

    # tail feathers
    $gB = New-Grad $rect $deep $mid
    New-Feather $g $null 512 690 424 912 24 $gB
    New-Feather $g $null 512 690 600 912 24 $gB
    $gB.Dispose()
    $gB = New-Grad $rect $mid $hot
    New-Feather $g $null 512 700 512 938 28 $gB
    $gB.Dispose()

    # body + head
    $gB = New-Grad $rect $mid $pale
    New-Feather $g $null 512 700 512 158 54 $gB
    $gB.Dispose()

    # crest
    $gB = New-Grad $rect $hot $pale
    New-Feather $g $null 512 185 512 92 17 $gB
    $gB.Dispose()
}

function Save-Icon {
    param($file, $size, $transparent)
    $bmp = New-Object System.Drawing.Bitmap($S, $S)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    if ($transparent) {
        $g.Clear([System.Drawing.Color]::Transparent)
        Draw-Phoenix $g 0.80
    } else {
        $g.Clear([System.Drawing.Color]::FromArgb(255, 0x0E, 0x12, 0x16))
        $glow = New-Object System.Drawing.Drawing2D.GraphicsPath
        $glow.AddEllipse(112, 112, 800, 800)
        $pgb = New-Object System.Drawing.Drawing2D.PathGradientBrush($glow)
        $pgb.CenterColor = [System.Drawing.Color]::FromArgb(255, 0x2A, 0x1C, 0x10)
        $pgb.SurroundColors = @([System.Drawing.Color]::FromArgb(255, 0x0E, 0x12, 0x16))
        $g.FillPath($pgb, $glow)
        $pgb.Dispose(); $glow.Dispose()
        Draw-Phoenix $g 0.86
    }
    $g.Dispose()

    $dir = Split-Path $file -Parent
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    $small = New-Object System.Drawing.Bitmap($size, $size)
    $gs = [System.Drawing.Graphics]::FromImage($small)
    $gs.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $gs.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $gs.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $gs.DrawImage($bmp, 0, 0, $size, $size)
    $gs.Dispose(); $bmp.Dispose()
    $small.Save($file, [System.Drawing.Imaging.ImageFormat]::Png)
    $small.Dispose()
    Write-Output ("{0}  {1}x{1}" -f $file, $size)
}

$dens = @{ 'mdpi' = 48; 'hdpi' = 72; 'xhdpi' = 96; 'xxhdpi' = 144; 'xxxhdpi' = 192 }
foreach ($k in $dens.Keys) {
    Save-Icon (Join-Path $out "mipmap-$k\ic_launcher.png") $dens[$k] $false
}
$fg = @{ 'mdpi' = 108; 'hdpi' = 162; 'xhdpi' = 216; 'xxhdpi' = 324; 'xxxhdpi' = 432 }
foreach ($k in $fg.Keys) {
    Save-Icon (Join-Path $out "mipmap-$k\ic_launcher_foreground.png") $fg[$k] $true
}
Write-Output 'done'
