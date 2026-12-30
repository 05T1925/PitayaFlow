package dev.pitayaflow.backend.upload;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class LinkImportServiceTest {
    @Test
    void productionConstructorRejectsMissingTransaction() {
        assertThrows(NullPointerException.class, () -> new LinkImportService(
                mock(JdbcTemplate.class), null, mock(QueueAdmissionService.class), "ocw.mit.edu"));
    }

    @Test
    void failedInsertRollsBackTheTransactionThatAdmittedTheImport() {
        var db = mock(JdbcTemplate.class);
        var admission = mock(QueueAdmissionService.class);
        var manager = mock(PlatformTransactionManager.class);
        var transaction = new TransactionTemplate(manager);
        var status = mock(TransactionStatus.class);
        when(manager.getTransaction(transaction)).thenReturn(status);
        when(db.update(startsWith("INSERT INTO pf_link_import"), any(Object[].class)))
                .thenThrow(new DataIntegrityViolationException("synthetic insert failure"));
        var service = new LinkImportService(db, transaction, admission, "ocw.mit.edu");

        assertThrows(DataIntegrityViolationException.class,
                () -> service.submit(5L, "https://ocw.mit.edu/courses/test", null, true));
        var order = inOrder(manager, admission, db);
        order.verify(manager).getTransaction(transaction);
        order.verify(admission).lockLane("LINK_IMPORT");
        order.verify(db).queryForList(contains("FROM pf_link_import"), eq(5L), anyString());
        order.verify(admission).admitInCurrentTx(5L, "LINK_IMPORT");
        order.verify(db).update(startsWith("INSERT INTO pf_link_import"), any(Object[].class));
        order.verify(manager).rollback(status);
        verify(manager, never()).commit(any());
    }
}
