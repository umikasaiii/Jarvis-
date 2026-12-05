# JARVIS su Honor 200: checklist per la beta isolata

Stato iniziale: **NON PROVATO SU DISPOSITIVO**. Inizia soltanto quando decidi tu; nessun test richiede di aggiornare o rimuovere l'app principale.

## Prima della prova

- Usa solo l'artefatto `app-debug-isolated` di un run CI verde del ramo di prova. Verifica build, SHA-256 e identificatore `com.simone.jarvismobile.debug.beta` prima di installarlo. Al primo avvio controlla che la versione principale sia ancora presente.
- Usa un PDF/DOCX, note, dati e promemoria finti. Non collegare vault reali, account cloud o PC Core. Se provi il ripristino, conserva a parte la chiave e una copia del backup di prova; non annotare la chiave nel report.

## Tre giorni

| Quando | Prova | Evidenza minima |
|---|---|---|
| Giorno 1 | Attiva un briefing e una regola di prova fin dalla prima mattina. Avvio a freddo; carica il modello già compatibile. Attiva modalità aereo; prova un fatto con fonte locale e uno assente, importa i due documenti, salva una nota e ritrovala dopo la riapertura. Prova Stop nella chat. Per la build con anteprima DOT, tocca «Chiamata DOT», fai due turni con il seguito vocale abilitato, prova «Interrompi e parla», poi «Chiudi chiamata» e verifica che il microfono si spenga. Ripeti passando in background e tornando alla chat. | Build e modello, risposta o errore per ogni caso, app principale intatta. |
| Giorno 2 | Schermo spento e un riavvio senza poi aprire l'app. Verifica promemoria e briefing attesi, senza duplicati. Prova focus audio/Bluetooth se disponibile. Crea e verifica un backup locale cifrato nell'isolata e ripristina i dati finti, controllando anche il riavvio richiesto se il ripristino include database o impostazioni. | Orari previsti/effettivi, differenze prima/dopo, eventuali errori di Diagnostica. |
| Giorno 3 | Completa tre mattine consecutive con briefing e regola attiva. Usa l'app normalmente, verifica stabilità, persistenza, batteria e assenza di duplicati. | Ora del terzo briefing, eventuali crash o consumo anomalo; nessun dato perso. |

Annota `PASS / FAIL / NON PROVATO`, con ID build e passaggi minimi. Fermati in caso di possibile perdita dati o se viene coinvolta l'app principale. Questa sintesi non sostituisce il [piano A/B/C](BETA_FINAL_HONOR200_TEST_PLAN.md): usa quello per i criteri completi e la roadmap corrente per le funzionalità cambiate (ad esempio l'indice ZIM). La prova PC, se voluta, resta separata e opzionale.
