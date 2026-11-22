package com.ticketing.ticket.cache;

import com.ticketing.ticket.domain.model.Ticket;
import com.ticketing.ticket.domain.repository.TicketRepository;
import com.ticketing.ticket.dto.response.TicketResponse;
import com.ticketing.ticket.mapper.TicketMapper;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The database read handed to L2: what it returns, and what a missing ticket becomes. */
class TicketReadThroughTest {

    final TicketL2Cache    l2         = mock(TicketL2Cache.class);
    final TicketRepository repository = mock(TicketRepository.class);
    final TicketMapper     mapper     = mock(TicketMapper.class);
    final TicketReadThrough readThrough = new TicketReadThrough(l2, repository, mapper);

    @BeforeEach
    void l2AlwaysCallsTheSource() {
        when(l2.ticket(eq("t1"), any())).thenAnswer(inv -> inv.<Supplier<TicketResponse>>getArgument(1).get());
    }

    @Test
    void anExistingTicketIsMappedFromTheDatabase() {
        Ticket entity = Ticket.builder().id("t1").build();
        TicketResponse dto = new TicketResponse();
        when(repository.findById("t1")).thenReturn(Optional.of(entity));
        when(mapper.toResponse(entity)).thenReturn(dto);

        assertThat(readThrough.ticket("t1")).isSameAs(dto);
    }

    @Test
    void aMissingTicketIsNotFound() {
        when(repository.findById("t1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> readThrough.ticket("t1"))
                .isInstanceOf(EntityNotFoundException.class)
                .hasMessage("Ticket not found: t1");
    }
}
