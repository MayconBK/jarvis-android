# Jarvis para Android

Assistente pessoal em português (voz + texto) que executa ações no celular. Projeto novo, escrito do zero em Kotlin + Jetpack Compose; não usa código do `Jarvis-Setup-0.9.0.exe`.

## O que faz
- **Conversa por voz nos dois sentidos**: o microfone fica aberto enquanto o Jarvis fala. Ele não para quando você fala por cima: continua até o fim, e só depois responde a tudo o que você disse nesse meio-tempo (várias falas viram uma só pergunta).
- Funciona com vários provedores de IA, escolhidos por lista: Claude (Anthropic), ChatGPT (OpenAI), Gemini (Google), Grok (xAI) e OpenRouter. Cada um usa a sua própria chave de API.
- O modelo escolhido decide quando usar ferramentas: abrir apps, pesquisar, timer, alarme, discador, navegação, lanterna, bateria, data/hora.
- Também aceita texto digitado.

## Como compilar
1. Abra a pasta no Android Studio (Ladybug ou mais novo) e deixe o Gradle sincronizar.
2. Conecte o Xiaomi 17T com depuração USB e clique em Run.
3. No app: **Ajustes** → escolha o provedor (Claude, ChatGPT, Gemini, Grok ou OpenRouter) → cole a chave dele → toque em **Atualizar lista de modelos** → escolha o modelo na lista → Salvar.
4. Toque em **🎙 Conversar**. Na primeira vez o app baixa o modelo de voz em português (~40 MB, do site do projeto Vosk) e pede permissão do microfone.

## Como a conversa simultânea funciona
O Claude não tem entrada/saída de áudio nativa, então o duplex é montado em camadas:

| Peça | O que faz | Arquivo |
|---|---|---|
| Microfone sempre aberto | `AudioRecord` com fonte `VOICE_COMMUNICATION` + cancelador de eco e supressor de ruído do aparelho | `DuplexAudio.kt` |
| Escuta contínua offline | Vosk (modelo pt pequeno) devolve texto parcial enquanto você fala e a frase final ao parar | `DuplexAudio.kt` |
| Resposta em streaming | Resposta chega por SSE e é quebrada em frases; cada frase vai para a fala assim que fica pronta | `LlmClient.kt`, `Agent.kt` |
| Fala em fila | TTS do Android com `QUEUE_ADD`; `stop()` corta tudo | `Speaker.kt` |
| Fila de falas | O que você diz enquanto ele fala vai para uma fila; quando ele termina, tudo é enviado junto como próximo turno | `JarvisViewModel.kt` |
| Filtro de eco | Descarta o que o microfone transcrever se for ≥60% igual ao que o Jarvis acabou de dizer (evita ele responder a si mesmo) | `JarvisViewModel.kt` |

## Estrutura
- `MainActivity.kt`: interface (Compose), permissão do microfone, ajustes.
- `JarvisViewModel.kt`: máquina de estados (ouvindo / pensando / falando), fila de falas e filtro de eco.
- `Agent.kt`: histórico e laço modelo → ferramenta → modelo.
- `Tools.kt`: ações do celular. Para criar uma ferramenta nova: declare em `definitions()` e trate em `run()`.

## Limites conhecidos
- Código não compilado nem testado em aparelho: pode precisar de pequenos ajustes de versão no Gradle ou na API do Vosk.
- **Use fones de ouvido para a melhor experiência.** No alto-falante o cancelamento de eco depende do aparelho; se vazar, o filtro de eco descarta o que for parecido com a fala do Jarvis, mas uma fala sua parecida com a dele também pode ser descartada. Ajuste `ECHO_MATCH` em `JarvisViewModel.kt`.
- O modelo Vosk pequeno erra mais que reconhecedores em nuvem, principalmente com nomes próprios e ruído.
- A conversa só funciona com o app na tela (o Android corta o microfone em segundo plano); ao sair do app ela para sozinha. Isso também poupa bateria: não há serviço rodando quando você não está conversando.
- Ao abrir outro app por comando de voz, a conversa pausa (o Jarvis sai da tela).
- A lista de modelos vem da API do provedor; alguns itens podem não servir para chat (ex.: modelos que só aceitam a API Responses da OpenAI). Se der erro, escolha outro.
- Ao trocar de provedor ou modelo a conversa recomeça do zero.
- A chave da API fica em SharedPreferences privado, sem criptografia.
- O HyperOS pode bloquear alarmes e abertura de apps; dê as permissões ao app.

## Próximos passos
1. Trocar o reconhecimento por um mais preciso (Whisper em nuvem/local) mantendo o barge-in.
2. Voz mais natural (TTS neural em vez do TTS do sistema).
3. Modelo local offline (llama.cpp / MLC) para 3–8B quantizado; cabe nos 12 GB do aparelho.
4. Mais ferramentas: mensagens, calendário, notificações (exige permissões extras).
