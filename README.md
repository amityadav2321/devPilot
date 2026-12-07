# DevPilot

## Run locally

1. Start PostgreSQL:

   ```powershell
   docker compose up -d postgres
   ```

2. Install and run the frontend:

   ```powershell
   cd client
   npm install
   npm run dev
   ```

3. In a second PowerShell window, configure and run the backend:

   ```powershell
   Copy-Item backend\src\main\resources\application.properties.example backend\src\main\resources\application.properties
   Copy-Item .env.example .env
   # Set the values in .env, then load them into the current PowerShell session.
   Get-Content .env | Where-Object { $_ -match '^[^#].*=.*$' } | ForEach-Object {
     $name, $value = $_ -split '=', 2
     [Environment]::SetEnvironmentVariable($name, $value, 'Process')
   }
   cd backend
   .\mvnw.cmd spring-boot:run
   ```

4. Open http://localhost:3000 and select **Continue with GitHub**.

## GitHub OAuth setup

Create a GitHub OAuth App and set its **Authorization callback URL** to exactly:

```
http://localhost:8080/login/oauth2/code/github
```

Put the OAuth app's client ID and client secret in `GITHUB_CLIENT_ID` and
`GITHUB_CLIENT_SECRET`. A missing or mismatched callback is what causes the
`login?error=oauth_failed` redirect.

For local AI fallback, install Ollama and run:

```powershell
ollama pull llama3.2:3b
ollama pull nomic-embed-text
```

`GOOGLE_API_KEY` is optional; when it is unavailable, chat falls back to Ollama.
