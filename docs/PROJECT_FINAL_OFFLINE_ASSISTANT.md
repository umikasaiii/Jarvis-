# Blocco finale JARVIS: Assistente personale offline

**Decisione, 5 dicembre 2026:** aggiungere alla fine della roadmap una modalità opzionale in Impostazioni che porti in JARVIS l'esperienza di un assistente personale continuativo, ispirata a Dot ma eseguita sul telefono. È un requisito della visione finale, non della Beta corrente. Stato: pianificato, non implementato.

## Esperienza

- Conversazione persistente in testo e voce con il modello locale; nome e stile configurabili.
- Modalità **Chiamata** dentro l'app: avvio e chiusura espliciti, indicatore microfono, conversazione continua a mani libere e possibilità di interrompere la risposta. Riconoscimento, modello e sintesi vocali locali; non è una telefonata verso un numero e non usa internet.
- Memoria e preferenze locali, modificabili e cancellabili. L'assistente distingue preferenze stabili da richieste valide solo per un compito.
- Compiti e piccoli flussi approvati dall'utente, con stato, promemoria e notifiche locali. Interventi proattivi solo nelle categorie abilitate e quando i dati necessari sono già sul telefono.
- Permessi per azione: anteprima e conferma per modifiche sensibili, possibilità di revocare autorizzazioni e fermare attività, storico comprensibile. Nessun accesso implicito a file, account o altri dispositivi.
- Nessuna dipendenza da account, cloud, Core PC o servizi Dot. Niente promesse di navigazione web, app esterne o messaggistica quando non c'è rete: l'interfaccia spiega quello che non può fare. Le esecuzioni in background rispettano i limiti Android.

## Sequenza e accettazione

Implementare **come ultimo blocco**, alle condizioni di J01 (post-release e nuova autorizzazione per attivare la fase), dopo la maturità Android, le verifiche di sicurezza e i prerequisiti pertinenti della roadmap. Riutilizzare l'orchestratore B06, il kernel e scheduler C02/C03, la voce D, le regole di azione E e memoria/backup esistenti: nessun secondo assistente o database. È un'estensione di J01, non un 51° macro-step.

Collaudo finale in modalità aereo con Core spento e dati di prova: conversazione che riprende dopo riavvio; chiamata in-app con più turni senza rete, interruzione e rilascio del microfono a fine chiamata; memoria leggibile, modificabile e cancellabile; compito autorizzato eseguito una sola volta e annullabile; azione sensibile fermata in attesa di conferma; notifica locale consegnata; richieste non fattibili degradano in modo trasparente. Il blocco è concluso solo dopo prove automatiche e collaudo Android reale.
