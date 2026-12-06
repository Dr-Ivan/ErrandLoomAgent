$ErrorActionPreference = 'Stop'

function Read-Choice([string] $Label, [string[]] $Choices, [string] $Default) {
    while ($true) {
        $answer = (Read-Host "$Label [$($Choices -join '/')], Enter = $Default").Trim()
        if ($answer -eq '') { $answer = $Default }
        foreach ($choice in $Choices) {
            if ($choice -eq $answer) { return $choice }
        }
        Write-Host "Выбери один из вариантов: $($Choices -join ', ')."
    }
}

function Read-YesNo([string] $Label, [string] $Default = 'нет') {
    return (Read-Choice $Label @('да', 'нет') $Default) -eq 'да'
}

function Read-WithDefault([string] $Label, [string] $Default) {
    $answer = (Read-Host "$Label [$Default]").Trim()
    if ($answer -eq '') { return $Default }
    return $answer
}

function Read-Port([string] $Label, [string] $Default) {
    while ($true) {
        $number = 0
        $answer = Read-WithDefault $Label $Default
        if ([int]::TryParse($answer, [ref]$number) -and $number -ge 1 -and $number -le 65535) {
            return $number
        }
        Write-Host 'Укажи порт от 1 до 65535.'
    }
}

function Read-Secret([string] $Label) {
    $secure = Read-Host $Label -AsSecureString
    if ($null -eq $secure) { return '' }
    $buffer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try {
        return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($buffer)
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($buffer)
        $secure.Dispose()
    }
}

function Get-Setting([string] $Name, [string] $Fallback) {
    $value = [Environment]::GetEnvironmentVariable($Name, 'Process')
    if ([string]::IsNullOrWhiteSpace($value)) { return $Fallback }
    return $value
}

function Set-RequiredSecret([string] $Name, [string] $Label) {
    if (-not [string]::IsNullOrWhiteSpace((Get-Setting $Name ''))) { return }
    $secret = Read-Secret $Label
    if ([string]::IsNullOrWhiteSpace($secret)) { throw "Для этого режима требуется $Name." }
    [Environment]::SetEnvironmentVariable($Name, $secret, 'Process')
}

function Import-Settings([string] $Path, [string[]] $Names) {
    foreach ($line in Get-Content -LiteralPath $Path -Encoding UTF8) {
        if ($line -match '^\s*([A-Z][A-Z_0-9]*)\s*=(.*)$' -and $Names -ccontains $Matches[1]) {
            $name = $Matches[1]
            $value = $Matches[2].Trim()
            if ($value.Length -ge 2 -and (
                    ($value.StartsWith('"') -and $value.EndsWith('"')) -or
                    ($value.StartsWith("'") -and $value.EndsWith("'")))) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            if (-not [string]::IsNullOrWhiteSpace($value) -and
                    [string]::IsNullOrWhiteSpace((Get-Setting $name ''))) {
                [Environment]::SetEnvironmentVariable($name, $value, 'Process')
            }
        }
    }
}

function Read-Workspace {
    $default = Join-Path $PSScriptRoot 'build\agent-workspace'
    while ($true) {
        $path = (Read-WithDefault 'Рабочая папка' $default).Trim('"')
        if ($path -eq $default -and -not (Test-Path -LiteralPath $default)) {
            [void][IO.Directory]::CreateDirectory($default)
        }
        $directory = Get-Item -LiteralPath $path -ErrorAction SilentlyContinue
        if ($directory -is [IO.DirectoryInfo]) { return $directory.FullName }
        Write-Host 'Укажи путь к существующему каталогу.'
    }
}

function Read-Budget {
    while ($true) {
        $text = (Read-WithDefault 'Бюджет рабочего ключа в USD' '0.05').Replace(',', '.')
        $budget = [decimal]0
        if ([decimal]::TryParse($text, [Globalization.NumberStyles]::AllowDecimalPoint,
                [Globalization.CultureInfo]::InvariantCulture, [ref]$budget) -and $budget -gt 0) {
            return $budget
        }
        Write-Host 'Введи положительную сумму в USD.'
    }
}

function Read-Session([string] $Java, [string[]] $JavaOptions, [string] $Workspace) {
    $json = & $Java @JavaOptions '--list-sessions' $Workspace
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось прочитать список сессий для выбранной папки.' }
    $saved = $json | ConvertFrom-Json
    $sessions = @($saved.sessions)
    if ($sessions.Count -eq 0) {
        Write-Host 'В этой папке пока нет сохранённых сессий.'
    } else {
        Write-Host 'Сохранённые сессии для этой папки'
        for ($i = 0; $i -lt $sessions.Count; $i++) {
            Write-Host ('  {0}. {1} (ходов: {2})' -f ($i + 1), $sessions[$i].id, $sessions[$i].turns)
        }
        if ($saved.hasMore) { Write-Host 'Показаны первые 30. Можно ввести UUID из строки «Сессия» предыдущего запуска.' }
    }
    while ($true) {
        $answer = (Read-Host 'Номер или UUID сессии (Enter = новая)').Trim()
        if ($answer -eq '') { return '' }
        $number = 0
        if ([int]::TryParse($answer, [ref]$number) -and $number -ge 1 -and $number -le $sessions.Count) {
            return [string]$sessions[$number - 1].id
        }
        $id = [Guid]::Empty
        if ([Guid]::TryParseExact($answer, 'D', [ref]$id)) { return $id.ToString() }
        Write-Host 'Введи номер из списка или UUID с дефисами.'
    }
}

function Invoke-ErrandLoom {
    Push-Location -LiteralPath $PSScriptRoot
    $originalOutput = [Console]::OutputEncoding
    try {
        Write-Host '1. Диалог с памятью'
        Write-Host '2. Одно поручение'
        Write-Host '3. Ожидание напоминаний'
        Write-Host '4. Локальное демо'
        Write-Host '5. Общая очередь в терминале'
        Write-Host '6. Воркер общей очереди'
        Write-Host '7. Telegram-бот'
        $mode = Read-Choice 'Режим' @('1', '2', '3', '4', '5', '6', '7') '1'
        $workspace = Read-Workspace
        $useGateway = $mode -in @('1', '2', '6')
        $useDatabase = $mode -in @('1', '3', '5', '6', '7')
        $localGateway = $false
        $memoryStack = $false
        $arguments = [Collections.Generic.List[string]]::new()
        if ($mode -eq '3') { $arguments.Add('--watch-reminders') }
        if ($mode -eq '5') { $arguments.Add('--queue') }
        if ($mode -eq '7') { $arguments.Add('--telegram') }
        if ($useGateway) {
            if ($mode -eq '6') {
                $arguments.Add('--worker')
            } else {
                $arguments.Add('--gateway')
            }
            if ($mode -eq '1') { $arguments.Add('--chat') }
            if (Read-YesNo 'Включить assist (поиск, календари, напоминания)?') {
                $arguments.Add('--assist')
                $settings = Join-Path $env:LOCALAPPDATA 'ErrandLoomAgent\applied-tools.env'
                if (-not (Test-Path -LiteralPath $settings -PathType Leaf)) { $settings = '' }
                $settings = Read-WithDefault 'Файл настроек assist (Enter = значение в скобках)' $settings
                if ($settings -ne '') {
                    Import-Settings $settings @('ERRANDLOOM_SEARCH_FOLDER_ID','ERRANDLOOM_SEARCH_API_KEY',
                        'ERRANDLOOM_CALDAV_URL','ERRANDLOOM_CALDAV_USER','ERRANDLOOM_CALDAV_PASSWORD',
                        'ERRANDLOOM_PUBLIC_ICS_URL','ERRANDLOOM_CALENDAR_ZONE')
                }
                if ($mode -eq '2') {
                    $useDatabase = Read-YesNo 'Подключить напоминания через PostgreSQL?'
                }
            }
            if (Read-YesNo 'Разрешить shell-команды в Docker-песочнице?') { $arguments.Add('--shell') }
            $pat = Read-Secret 'GitHub PAT (Enter = без MCP)'
            $env:ERRANDLOOM_GITHUB_MCP_TOKEN = $null
            if ($pat -ne '') {
                if ($pat -cnotmatch '\A[A-Za-z0-9._~-]{1,512}\z') { throw 'GitHub PAT содержит недопустимые символы.' }
                $env:ERRANDLOOM_GITHUB_MCP_TOKEN = $pat
                $arguments.Add('--mcp')
            }
            $localGateway = Read-YesNo 'Запустить локальный LiteLLM через Docker? (нет = шлюз уже запущен)' 'да'
            if ($localGateway) {
                $providerEnv = Read-WithDefault 'Env-файл Docker Compose' (Join-Path $env:LOCALAPPDATA 'ErrandLoomAgent\.env.txt')
                $providerEnv = (Get-Item -LiteralPath $providerEnv.Trim('"')).FullName
                Import-Settings $providerEnv @('LITELLM_MASTER_KEY','ERRANDLOOM_POSTGRES_PASSWORD','ERRANDLOOM_DB_PASSWORD',
                    'ERRANDLOOM_GATEWAY_PORT','ERRANDLOOM_DB_PORT','ERRANDLOOM_OTLP_PORT','ERRANDLOOM_JAEGER_PORT',
                    'ERRANDLOOM_LLM_MODEL','ERRANDLOOM_LLM_API_KEY','COMPOSE_PROJECT_NAME')
                $projectName = Read-WithDefault 'Имя Compose-проекта (тот же проект = тот же том)' (Get-Setting 'COMPOSE_PROJECT_NAME' 'gateway')
                if ($projectName -cnotmatch '\A[a-z0-9][a-z0-9_-]*\z') { throw 'Недопустимое имя Compose-проекта.' }
                $memoryStack = $useDatabase -or (Read-YesNo 'У этого Compose-проекта подключён стек памяти?' 'да')
                $port = Read-Port 'Порт LiteLLM' (Get-Setting 'ERRANDLOOM_GATEWAY_PORT' '4000')
                $env:ERRANDLOOM_GATEWAY_PORT = [string]$port
                Set-RequiredSecret 'LITELLM_MASTER_KEY' 'Мастер-ключ LiteLLM'
                Set-RequiredSecret 'ERRANDLOOM_POSTGRES_PASSWORD' 'Пароль PostgreSQL для LiteLLM'
                $env:ERRANDLOOM_LLM_ENDPOINT = "http://127.0.0.1:$port/v1/chat/completions"
                $env:ERRANDLOOM_OTLP_TRACES_ENDPOINT = 'http://127.0.0.1:' + (Get-Setting 'ERRANDLOOM_OTLP_PORT' '4318') + '/v1/traces'
                $models = @('yandex-demo', 'yandex-flash')
                $defaultModel = Get-Setting 'ERRANDLOOM_LLM_MODEL' 'yandex-demo'
                if ($models -notcontains $defaultModel) { $defaultModel = 'yandex-demo' }
                $env:ERRANDLOOM_LLM_MODEL = Read-Choice 'Модель' $models $defaultModel
            } else {
                $env:ERRANDLOOM_LLM_ENDPOINT = Read-WithDefault 'Адрес работающего LLM-шлюза' (
                    Get-Setting 'ERRANDLOOM_LLM_ENDPOINT' 'http://127.0.0.1:4000/v1/chat/completions')
                $env:ERRANDLOOM_LLM_MODEL = Read-WithDefault 'Имя модели' (Get-Setting 'ERRANDLOOM_LLM_MODEL' 'yandex-demo')
            }
        }

        if ($useDatabase -or $memoryStack) {
            $env:ERRANDLOOM_DB_PORT = [string](Read-Port 'Порт PostgreSQL для агента' (Get-Setting 'ERRANDLOOM_DB_PORT' '55432'))
            Set-RequiredSecret 'ERRANDLOOM_DB_PASSWORD' 'Пароль роли errandloom_app (из настроек этого стека)'
        }
        if ($localGateway) {
            $compose = @('compose', '-p', $projectName, '--env-file', $providerEnv, '-f', 'infra/gateway/compose.yaml')
            if ($memoryStack) { $compose += @('-f', 'infra/gateway/compose.memory.yaml') }
            $env:YAGPT_FOLDER_ID = $null
            $env:YAGPT_API_KEY = $null
            & docker.exe @compose up -d --wait --wait-timeout 180
            if ($LASTEXITCODE -ne 0) { throw 'Локальный LiteLLM не запустился.' }
            $keyDefault = 'нет'
            if ([string]::IsNullOrWhiteSpace($env:ERRANDLOOM_LLM_API_KEY)) { $keyDefault = 'да' }
            if (Read-YesNo 'Выпустить рабочий ключ LiteLLM с бюджетом?' $keyDefault) {
                $alias = 'interactive-' + [Guid]::NewGuid().ToString('N')
                & .\infra\gateway\New-ErrandLoomKey.ps1 -Port $port -KeyAlias $alias -BudgetUsd (Read-Budget) -IncludeMemory:$memoryStack
            }
        }
        if ($useGateway) {
            Set-RequiredSecret 'ERRANDLOOM_LLM_API_KEY' 'Рабочий ключ LLM-шлюза'
            if ($env:ERRANDLOOM_LLM_API_KEY -ceq $env:LITELLM_MASTER_KEY) {
                throw 'Для модели укажи рабочий ключ с бюджетом.'
            }
        }
        if ($mode -eq '2' -and -not $useDatabase) { $env:ERRANDLOOM_DB_PASSWORD = $null }
        if ($mode -eq '7') {
            $env:ERRANDLOOM_TELEGRAM_OWNER_ID = Read-WithDefault 'Числовой ID владельца Telegram' (
                Get-Setting 'ERRANDLOOM_TELEGRAM_OWNER_ID' '')
            Set-RequiredSecret 'ERRANDLOOM_TELEGRAM_BOT_TOKEN' 'Токен Telegram-бота'
        }

        $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else {
            (Get-Command java.exe -CommandType Application).Source
        }
        if (-not (Test-Path -LiteralPath $java -PathType Leaf)) { throw 'Укажи путь к JDK 25 в JAVA_HOME.' }
        & .\gradlew.bat --console=plain installDist
        if ($LASTEXITCODE -ne 0) { throw 'Сборка приложения не завершилась.' }
        $classpath = Join-Path $PSScriptRoot 'build\install\ErrandLoomAgent\lib\*'
        $javaOptions = @('-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-cp', $classpath, 'com.errandloom.agent.cli.Main')
        [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
        if ($mode -in @('1', '5')) {
            $id = Read-Session $java $javaOptions $workspace
            if ($id -ne '') {
                $arguments.Add('--session')
                $arguments.Add($id)
            }
        }
        $arguments.Add($workspace)
        $shown = $arguments | ForEach-Object { "'" + $_.Replace("'", "''") + "'" }
        Write-Host ('Параметры запуска: ' + ($shown -join ' '))
        $javaArguments = $arguments.ToArray()
        & $java @javaOptions @javaArguments
        $script:launcherExit = $LASTEXITCODE
    } finally {
        [Console]::OutputEncoding = $originalOutput
        Pop-Location
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    try {
        Invoke-ErrandLoom
        exit $script:launcherExit
    } catch {
        [Console]::Error.WriteLine($_.Exception.Message)
        exit 1
    }
}
