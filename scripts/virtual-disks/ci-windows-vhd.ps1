param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("setup", "cleanup")]
    [string]$Action
)

$ErrorActionPreference = "Stop"
$baseDir = if ($env:RUNNER_TEMP) { $env:RUNNER_TEMP } else { $env:TEMP }
$defaultVhd = Join-Path $baseDir "kufus-ci-test.vhdx"
$vhdPath = if ($env:KUFUS_TEST_VHD_PATH) { $env:KUFUS_TEST_VHD_PATH } else { $defaultVhd }

function Invoke-DiskpartScript {
    param([string]$ScriptText)
    $tmp = [System.IO.Path]::GetTempFileName()
    try {
        Set-Content -Path $tmp -Value $ScriptText -Encoding Ascii
        $output = & diskpart.exe /s $tmp 2>&1
        $exitCode = $LASTEXITCODE
        $output | ForEach-Object { Write-Host $_ }
        if ($exitCode -ne 0) {
            throw "diskpart failed with exit code $exitCode"
        }
    } finally {
        Remove-Item -Path $tmp -Force -ErrorAction SilentlyContinue
    }
}

switch ($Action) {
    "setup" {
        if (Test-Path $vhdPath) {
            Invoke-DiskpartScript @"
select vdisk file="$vhdPath"
detach vdisk noerr
"@
            Remove-Item -Path $vhdPath -Force -ErrorAction SilentlyContinue
        }

        Invoke-DiskpartScript @"
create vdisk file="$vhdPath" maximum=128 type=expandable
select vdisk file="$vhdPath"
attach vdisk
attributes disk clear readonly noerr
online disk noerr
convert gpt
create partition primary size=48
format fs=fat32 label="KUFUSCI" quick
assign
create partition primary size=48
format fs=fat32 label="KUFUSHID" quick
remove noerr
list volume
"@

        Start-Sleep -Seconds 2
        $resolvedVhd = (Resolve-Path $vhdPath).Path
        $disk = $null
        if (Get-Command Get-DiskImage -ErrorAction SilentlyContinue) {
            $disk = Get-DiskImage -ImagePath $resolvedVhd -ErrorAction SilentlyContinue |
                Get-Disk -ErrorAction SilentlyContinue |
                Select-Object -First 1
        }
        if (-not $disk) {
            $disk = Get-Disk | Where-Object {
                -not $_.IsBoot -and -not $_.IsSystem -and $_.Location -ieq $resolvedVhd
            } | Select-Object -First 1
        }
        if (-not $disk) {
            throw "Unable to locate attached test VHDX disk for $resolvedVhd"
        }
        if ($disk.IsBoot -or $disk.IsSystem -or $disk.Size -lt 64MB -or $disk.Size -gt 256MB) {
            throw "Safety check failed for disk $($disk.Number): Size=$($disk.Size) IsBoot=$($disk.IsBoot) IsSystem=$($disk.IsSystem)"
        }

        $disk | Format-List Number, FriendlyName, Location, BusType, Size, OperationalStatus, IsReadOnly
        Get-Partition -DiskNumber $disk.Number | Format-Table PartitionNumber, DriveLetter, Size, Type

        $devicePath = "\\.\PhysicalDrive$($disk.Number)"
        Write-Host "Prepared test VHD device: $devicePath ($resolvedVhd)"
        if ($env:GITHUB_ENV) {
            "KUFUS_TEST_VHD_DEVICE=$devicePath" | Out-File -FilePath $env:GITHUB_ENV -Encoding utf8 -Append
            "KUFUS_TEST_VHD_PATH=$resolvedVhd" | Out-File -FilePath $env:GITHUB_ENV -Encoding utf8 -Append
            "KUFUS_REQUIRE_VHD_TESTS=1" | Out-File -FilePath $env:GITHUB_ENV -Encoding utf8 -Append
        }
    }
    "cleanup" {
        if (Test-Path $vhdPath) {
            Invoke-DiskpartScript @"
select vdisk file="$vhdPath"
detach vdisk noerr
"@
            Remove-Item -Path $vhdPath -Force -ErrorAction SilentlyContinue
            Write-Host "Detached and removed test VHDX: $vhdPath"
        }
    }
}
