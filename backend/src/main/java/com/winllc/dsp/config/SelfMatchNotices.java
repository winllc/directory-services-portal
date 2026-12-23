package com.winllc.dsp.config;

import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.SelfMatch;
import com.winllc.dsp.schema.SchemaIndex;
import com.winllc.dsp.schema.SchemaService;
import com.winllc.dsp.schema.SelfMatchCheck;
import com.winllc.dsp.service.SelfMatchWriters;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.store.StoreData;
import com.winllc.dsp.util.LogSafe;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Says at startup in which definitions self service by an attribute is refused, and why, so that
 * an upgrade does not turn it off without a word (P2-ENT-02): people with a write grant on another
 * definition can change the attribute it matches by. With SELF_MATCH_TRUST_WRITERS=true, says
 * which definitions rely on that acceptance. Nothing fails to start.
 */
@Component
public class SelfMatchNotices {
  private static final Logger log = LoggerFactory.getLogger(SelfMatchNotices.class);
  static final int MAX_NOTICES = 50;

  private final ConfigStore store;
  private final SchemaService schema;
  private final SelfMatchWriters writers;

  public SelfMatchNotices(ConfigStore store, SchemaService schema, SelfMatchWriters writers) {
    this.store = store;
    this.schema = schema;
    this.writers = writers;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void report() {
    List<String> notices;
    try {
      notices = notices(store.snapshot());
    } catch (RuntimeException e) {
      log.warn("Self service by attribute could not be checked at startup: {}", LogSafe.of(String.valueOf(e.getMessage())));
      return;
    }
    notices.stream().limit(MAX_NOTICES).forEach(n -> log.warn("{}", LogSafe.of(n)));
    if (notices.size() > MAX_NOTICES) log.warn("... and {} more definitions", notices.size() - MAX_NOTICES);
  }

  /** The schema's names for attributes, or null when the directory does not answer now (names are then compared as written). */
  private SchemaIndex index(DirectoryDefinition def) {
    try {
      return schema.mergedIndex(def.directory());
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** One line for each definition whose attribute matching other writers can undermine. */
  public List<String> notices(StoreData data) {
    List<String> out = new ArrayList<>();
    boolean trusted = writers.trusted();
    for (DirectoryDefinition def : data.definitions) {
      if (!(def.selfMatch() instanceof SelfMatch.Attribute)) continue;
      SchemaIndex index = index(def);
      // Matching by the user's DN is never refused, but those who can name themselves in an entry should be known.
      String note = SelfMatchCheck.writersNote(def, data.definitions, data.forms, index, writers.untrusted(data));
      if (note != null) {
        out.add("Self service in \"" + def.name() + "\": " + note + ". It stays on; make that field read-only for them if they should not"
            + " decide whose the entries are.");
      }
      String problem = SelfMatchCheck.writersProblem(def, data.definitions, data.forms, index, writers.untrusted(data));
      if (problem == null) continue;
      out.add(trusted
          ? "Self service in \"" + def.name() + "\" relies on SELF_MATCH_TRUST_WRITERS=true: " + problem + "."
          : "Self service in \"" + def.name() + "\" is REFUSED: " + problem + ". One of them could make another person's entry count as"
              + " their own. To accept that for this installation, set SELF_MATCH_TRUST_WRITERS=true.");
    }
    return out;
  }
}
