$ErrorActionPreference = "Stop"

$key = Read-Host "PayU Merchant Key (from the PayU dashboard)"
if ([string]::IsNullOrWhiteSpace($key) -or $key.Length -gt 100) {
    throw "Enter the Merchant Key shown in your PayU dashboard."
}

$saltSecure = Read-Host "PayU Salt (hidden input)" -AsSecureString
$saltBstr = [IntPtr]::Zero
$salt = $null
$old = @{}
foreach ($name in @("PAYU_KEY", "PAYU_SALT", "PAYU_MODE", "PUBLIC_API_URL", "PORT", "FRONTEND_ORIGIN")) {
    $old[$name] = [Environment]::GetEnvironmentVariable($name, "Process")
}
try {
    $saltBstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($saltSecure)
    $salt = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($saltBstr)
    if ([string]::IsNullOrWhiteSpace($salt)) { throw "PayU Salt cannot be empty." }

    $env:PAYU_KEY = $key.Trim()
    $env:PAYU_SALT = $salt
    $env:PAYU_MODE = "test"
    $env:PUBLIC_API_URL = "http://localhost:8085"
    $env:PORT = "8085"
    $env:FRONTEND_ORIGIN = "http://localhost:8085"
    & (Join-Path $PSScriptRoot "..\run-backend.ps1")
} finally {
    foreach ($name in @("PAYU_KEY", "PAYU_SALT", "PAYU_MODE", "PUBLIC_API_URL", "PORT", "FRONTEND_ORIGIN")) {
        if ($null -ne $old[$name]) { [Environment]::SetEnvironmentVariable($name, $old[$name], "Process") }
        else { Remove-Item "Env:$name" -ErrorAction SilentlyContinue }
    }
    if ($saltBstr -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($saltBstr) }
    if ($null -ne $saltSecure) { $saltSecure.Dispose() }
    $salt = $null
}
