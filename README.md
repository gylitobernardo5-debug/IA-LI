# IA Ii — Assistente Android Inteligente (Português de Moçambique)

Aplicação Android nativa construída em **Kotlin + Jetpack Compose + Material 3**, com controlo por voz, leitura estrutural acessível (**sem capturas de ecrã**), botão flutuante estático e não arrastável, fila FIFO segura, navegação inteligente orientada a objetivos e arquitetura modular multi-motor de IA.

## Funcionalidades principais

- **Reconhecimento de voz nativo (`pt-MZ`)**: usa `SpeechRecognizer` com suporte natural a português de Moçambique, europeu, brasileiro e expressões informais, além de síntese de voz (`TextToSpeech`) opcional.
- **Leitura inteligente sem fotografias**: `IaIiAccessibilityService` lê exclusivamente a árvore acessível (`AccessibilityNodeInfo`, `canTakeScreenshot="false"`). O módulo `PrivacySanitizer` oculta campos de senha, códigos OTP, e-mails, cartões e telefones antes de enviar texto aos motores de IA.
- **Botão flutuante estático e seguro**: `FloatingOverlayService` em primeiro plano, fixo em 6 posições configuráveis nas Definições. Não pode ser arrastado, não possui alças, não possui animações e não possui botão de reinício. Inclui controlo de iniciar/cancelar e **paragem de emergência**.
- **Arquitetura multi-motor modular**:
  - **Google Gemini** (API direta via cabeçalho `x-goog-api-key`, sem dependência de Firebase), **Groq**, **Cerebras**, **OpenRouter**, **Hugging Face Router** e fornecedores **OpenAI-compatible** personalizados com chaves encriptadas localmente em **AES-256-GCM (Android Keystore)**.
  - Seleção manual ou automática, teste de ligação, descoberta de modelos disponíveis, gestão de cooldown (HTTP 429) e fallback automático.
- **Segurança antes da execução**: validação de schema JSON estrita (`ActionPlanParser` + `ActionValidator`), bloqueio de ações desconhecidas/reinício/contorno de autenticação e diálogo de confirmação explícita para pagamentos, compras, eliminação, publicação e envio de mensagens.
- **Índice local de aplicações**: `AppDiscoveryManager` + `PackageChangeReceiver` + `AppFuzzyMatcher` com resolução de nomes aproximados e deteção de ambiguidade.
- **Navegação orientada ao objetivo**: `SmartNavigator` deteta separadores, scroll vertical/horizontal, fim de página, repetição de ecrãs por fingerprint SHA-256 e limite configurável de passos.
- **Diagnóstico em tempo real**: verifica AccessibilityService, sobreposição, microfone, notificações, internet, motores configurados, fila FIFO, compatibilidade do dispositivo e registo de erros.

## Estrutura do projeto

- `app/src/main/java/com/example/MainActivity.kt` — atividade principal (`enableEdgeToEdge`) e pedidos nativos de permissão.
- `app/src/main/java/com/example/iaii/ui/` — interface minimalista **sem animações** e layout adaptativo (`NavigationBar` / `NavigationRail`).
- `app/src/main/java/com/example/iaii/accessibility/` — serviço nativo, parser da árvore e sanitização de privacidade.
- `app/src/main/java/com/example/iaii/voice/` — reconhecimento e síntese de voz em português.
- `app/src/main/java/com/example/iaii/engines/` — fornecedores modulares de IA e registo.
- `app/src/main/java/com/example/iaii/ai/` — construção de prompts e orquestrador com fallback.
- `app/src/main/java/com/example/iaii/navigation/` — navegação orientada a objetivos e deteção de ciclos.
- `app/src/main/java/com/example/iaii/execution/` — schema de ações, validação, fila FIFO e coordenador.
- `app/src/main/java/com/example/iaii/applications/` — descoberta local, recetor de pacotes e fuzzy matcher.
- `app/src/main/java/com/example/iaii/security/` — Android Keystore AES-256-GCM e política de risco.
- `app/src/main/java/com/example/iaii/storage/` — Room database, preferências e repositório seguro de chaves.
- `app/src/main/java/com/example/iaii/diagnostics/` — verificações de sistema e compatibilidade.
- `app/src/main/java/com/example/iaii/settings/` — posições fixas e serviço do botão flutuante estático.
- `app/src/main/java/com/example/iaii/notifications/` — notificação persistente com ação de paragem imediata.

## Configuração no telemóvel

1. Instale o APK gerado e abra **IA Ii**.
2. Aceda a **Definições** e autorize manualmente:
   - **Serviço de Acessibilidade** (`IA Ii — Leitura Acessível`).
   - **Microfone** (para voz nativa).
   - **Sobreposição sobre outras apps** e **Notificações** (opcional, se quiser usar o botão flutuante fixo).
3. Aceda a **Motores**, introduza a API key do seu fornecedor preferido (ex: Groq, Cerebras, OpenRouter, Hugging Face ou endpoint HTTPS compatível), clique em **Guardar** e depois em **Testar ligação**.

## GitHub Actions e exportação

O workflow está configurado em `.github/workflows/android-build.yml`:
- Executa em cada `push` para `main`, tags `v*` ou manualmente (`workflow_dispatch`).
- Para gerar **APK release assinado**, defina nos *GitHub Secrets* do repositório:
  - `RELEASE_KEYSTORE_BASE64`
  - `RELEASE_STORE_PASSWORD`
  - `RELEASE_KEY_PASSWORD`
- Nunca guarde chaves de API nem senhas diretamente no código-fonte.

## Limitações conhecidas

1. **Testes instrumentados em emulador**: o ambiente de construção não possui ADB nem emulador Android; por isso os testes executados automaticamente são unitários JVM e Robolectric (`@Config(sdk = [36])`).
2. **Ecrãs protegidos / DRM / apps bancárias**: aplicações que bloqueiam acessibilidade (`FLAG_SECURE` ou árvores vazias) podem limitar a leitura estrutural sem capturas de ecrã.
3. **Reconhecimento de voz offline**: a disponibilidade de `pt-MZ` offline depende dos pacotes de idioma instalados no dispositivo Android.
