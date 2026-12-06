# Blocco finale JARVIS: Assistente personale offline

**Decisione, 5 dicembre 2026:** aggiungere alla fine della roadmap una modalità opzionale in Impostazioni che porti in JARVIS l'esperienza di un assistente personale continuativo, ispirata a Dot ma eseguita sul telefono. È un requisito della visione finale, non della Beta corrente. Stato: pianificato, non implementato.

## Esperienza

- Conversazione persistente in testo e voce con il modello locale; nome e stile configurabili.
- Modalità **Chiamata** dentro l'app: avvio e chiusura espliciti, indicatore microfono, conversazione continua a mani libere e possibilità di interrompere la risposta. Riconoscimento, modello e sintesi vocali locali; non è una telefonata verso un numero e non usa internet.
- Memoria e preferenze locali, modificabili e cancellabili. L'assistente distingue preferenze stabili da richieste valide solo per un compito.
- Compiti e piccoli flussi approvati dall'utente, con stato, promemoria e notifiche locali. Interventi proattivi solo nelle categorie abilitate e quando i dati necessari sono già sul telefono.
- Permessi per azione: anteprima e conferma per modifiche sensibili, possibilità di revocare autorizzazioni e fermare attività, storico comprensibile. Nessun accesso implicito a file, account o altri dispositivi.
- Nessuna dipendenza da account, cloud, Core PC o servizi Dot. Niente promesse di navigazione web, app esterne o messaggistica quando non c'è rete: l'interfaccia spiega quello che non può fare. Le esecuzioni in background rispettano i limiti Android.

### Chiamata: tono variabile e dialogo al livello di Dot

**Requisito di Simone, 6 dicembre 2026.** La modalità finale deve dare la stessa esperienza di dialogo in chiamata di Dot. Non basta leggere ad alta voce le risposte o premere un pulsante per ogni turno.

- **Voce espressiva e coerente.** Lo stesso timbro si mantiene riconoscibile mentre ritmo, pause, enfasi e intonazione si adattano al contesto (spiegare, fare una domanda, leggere un esempio o cambiare lingua). Non limitarsi a variare velocità e altezza in modo fisso. Usare una voce autorizzata.
- **Scambio a mani libere.** Più turni consecutivi senza toccare lo schermo, memoria del contesto, pause naturali senza troncare la frase, risposta che inizia appena pronta. Se Simone parla sopra JARVIS, l'audio si ferma, la nuova frase viene ascoltata e la risposta interrotta non riparte. La chiusura ferma l'audio e rilascia il microfono.
- **Offline dall'inizio alla fine.** Prova su Honor 200 in modalità aereo con Core spento; funzionano riconoscimento, dialogo e sintesi. Valutare italiano e i passaggi in inglese e giapponese senza cambiare identità vocale.
- **Criterio di accettazione.** Confronto d'ascolto con Dot sulle stesse situazioni (domanda, spiegazione, cambio lingua e interruzione), misure di tempo a primo audio e arresto dell'audio all'interruzione, e approvazione di Simone per naturalezza, tono e continuità. Non dichiarare timbro identico: non è verificata una disponibilità della voce Dot originale come modello autorizzato installabile offline. Se il timbro resta diverso, dichiararlo prima del collaudo; la parità dell'esperienza resta il requisito.

## Sequenza e accettazione

Implementare **come ultimo blocco**, alle condizioni di J01 (post-release e nuova autorizzazione per attivare la fase), dopo la maturità Android, le verifiche di sicurezza e i prerequisiti pertinenti della roadmap. Riutilizzare l'orchestratore B06, il kernel e scheduler C02/C03, la voce D, le regole di azione E e memoria/backup esistenti: nessun secondo assistente o database. È un'estensione di J01, non un 51° macro-step.

Collaudo finale in modalità aereo con Core spento e dati di prova: conversazione che riprende dopo riavvio; chiamata in-app con più turni senza rete, interruzione e rilascio del microfono a fine chiamata; memoria leggibile, modificabile e cancellabile; compito autorizzato eseguito una sola volta e annullabile; azione sensibile fermata in attesa di conferma; notifica locale consegnata; richieste non fattibili degradano in modo trasparente. Il blocco è concluso solo dopo prove automatiche e collaudo Android reale.

## JARVIS DOT — Android Autonomous Personal Agent

Registro operativo di **J01**, da usare dopo i prerequisiti della roadmap. I 12 motori del brief sono responsabilità logiche: non creare 12 processi o servizi separati. Le fasi sotto sono sotto-step, non nuovi macro-step. Legenda: **parziale** = componenti riutilizzabili, non accettazione DOT; **pianificato** = nessun risultato DOT verificato; **in attesa** = verifica hardware o gate richiesti.

| ID | Priorità | Dipende da | Stato | Incremento e criterio d'uscita | Rischio da verificare |
|---|---|---|---|---|---|
| DOT-A00 | P0 | Nessuna per l'audit preliminare; gate J01 prima del codice | Roadmap aggiornata, audit preliminare | Inventario con file e prove, gap analizzati, baseline di build/test legata a un commit | Confondere componenti esistenti con flussi DOT completi |
| DOT-A01 | P0 | A00, B03/B06, F | Parziale | Riutilizzare runtime, routing e Room. Stati e budget deterministici, sostituzione modello senza perdere dati; migrazione non distruttiva e smoke offline | RAM, formati modello e migrazioni |
| DOT-A02 | P0 | A01 | Parziale | Profilo e memoria unica; fonti, correzione, cancellazione e coerenza di cache/indici/backup; modalità privata verificata | Dati sensibili e memorie obsolete |
| DOT-A03 | P0 | A01, C02/C03 | Parziale | Obiettivi e lavoro persistente sullo scheduler esistente; test di riavvio/process death, deduplica e comportamenti con permessi negati | Doppie esecuzioni e limiti Android |
| DOT-A04 | P0 | A01, E01/F | Parziale | Strumenti e policy esistenti; default deny, autorizzazioni granulari, anteprima, revoca e stop. Test con input non valido o non autorizzato | Azioni non confermate e dati fuori ambito |
| DOT-A05 | P0 | A03, A04, B06 | Pianificato | Planner/Executor/Verifier/Recovery integrati; flusso reale documento selezionato → nota → task, con prove, timeout, retry limitato e ripresa | Falsi successi, loop e duplicati |
| DOT-A06 | P1 | A02, A03, A05 | Pianificato | Proattività con consenso, orari silenziosi, deduplica, limiti e feedback; verificare un trigger locale e nessuna auto-modifica delle policy | Rumore e consumo in background |
| DOT-A07 | P1 | A02, A03 | Pianificato | Tutor a percorsi configurabili, testo sempre disponibile; due lezioni con adattamento osservabile e ripresa dopo arresto del processo | Scambiare una stima per una competenza acquisita |
| DOT-A08 | P1 | A04, A05, B01/B02, A04 Android | Parziale | Riutilizzare RAG, import e fonti; file prodotti verificabili, fonti non disponibili esplicite; nessuna azione da istruzioni trovate nei documenti | Iniezione indiretta e citazioni errate |
| DOT-A09 | P1 | A04/A05 | Pianificato | Azioni Android tramite API/intent autorizzati, con alternativa manuale; niente root, privilegi impliciti o uso PC | Accesso oltre i permessi o a schermate protette |
| DOT-A10 | P1 | A05, D, E | Pianificato | UI integrata, attività e diagnostica; chiamata in-app offline espressiva e comparabile a Dot, turni a mani libere, interruzione naturale e rilascio del microfono; misure di latenza, RAM e batteria | ANR/OOM, calore, perdita di continuità audio |
| DOT-A11 | Opz. | A04, A08 | Futuro opzionale | Connettori Android isolati, spenti di default e revocabili; test che il nucleo non usi la rete senza consenso | Trasmissioni silenziose; non blocca Android offline |
| DOT-A12 | P0 | A01–A10, gate di sicurezza e Honor | In attesa | Test automatici e su Honor per migrazioni, ripristino, modalità aereo, chiamata e workflow; evidenze, limiti dichiarati e approvazione separata per eventuale pubblicazione | Confondere build, emulatore e dispositivo reale |

### Evidenze preliminari da riusare

- **Chat/voce:** `SessionCoordinator` coordina chat e voce. Il [test di passaggio chat–voce](https://github.com/umikasaiii/Jarvis-/actions/runs/47500804016) ha usato il coordinatore reale con motori simulati. Non dimostra chiamata continua, latenza o qualità audio sull'Honor.
- **Persistenza e scheduler:** `JarvisDatabase` (Room v15 sul ramo ispezionato) contiene memoria conversazionale e task; `AssistantTaskWorker` usa WorkManager. Sono basi da verificare per obiettivi e job multi-step, non prova del loro completamento.
- **Documenti e ricerca:** `DocumentImportManager` gestisce l'importazione; la [ripresa ZIM](https://github.com/umikasaiii/Jarvis-/actions/runs/47523028277) è verificata con fixture su emulatore. Non prova qualità del modello locale o agenti specializzati.
- **Recupero e sicurezza:** `BackupRepository` è il punto di partenza; [restore incrementale con archivio di prova](https://github.com/umikasaiii/Jarvis-/actions/runs/47446221428) verificato su emulatore. Resta da qualificare la migrazione DOT, la revoca durante un job e il ripristino su installazione pulita.
- **Prossima verifica ammessa:** audit completo dei componenti esistenti e matrice capacità → implementazione → evidenza, senza anticipare J01. I modelli esatti, la compatibilità e i limiti hardware restano da accertare; nessun modello futuro è un prerequisito.

## JARVIS DOT — PC / Desktop Extension (futuro)

Estensione separata nell'area I, **non in implementazione**: runtime e worker desktop, modelli più grandi, Computer Use e sincronizzazione cifrata con revoca e gestione conflitti. L'Android continua a operare con Core spento; ora si definiscono soltanto confini e versionamento quando necessari, senza dipendenze desktop nell'APK.
