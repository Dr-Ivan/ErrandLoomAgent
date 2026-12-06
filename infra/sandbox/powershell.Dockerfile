FROM mcr.microsoft.com/dotnet/sdk:10.0-noble@sha256:8c6edfb26c85153f236d26efebd9ad349aec403583f343f201ee67838b23658d
ENV HOME=/tmp \
    XDG_CACHE_HOME=/tmp/.cache \
    POWERSHELL_TELEMETRY_OPTOUT=1 \
    POWERSHELL_UPDATECHECK=Off \
    DOTNET_EnableDiagnostics=0
ENTRYPOINT ["/usr/bin/pwsh", "-NoLogo", "-NoProfile", "-NonInteractive", "-File", "/sandbox/command.ps1"]
