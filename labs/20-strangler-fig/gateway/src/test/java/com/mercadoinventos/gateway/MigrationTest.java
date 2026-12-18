package com.mercadoinventos.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mercadoinventos.gateway.Migration.Target;
import org.junit.jupiter.api.Test;

class MigrationTest {

    @Test
    void a_manual_change_keeps_what_is_not_given_and_is_no_longer_a_stage() {
        Migration changed = Migration.ofStage(3).with(null, 50, null);

        assertThat(changed).isEqualTo(new Migration(0, Target.NEW, 50, true));
    }

    @Test
    void invalid_states_cannot_even_be_built() {
        assertThatThrownBy(() -> new Migration(0, Target.NEW, 101, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Migration(0, Target.NEW, 10, false))
            .hasMessageContaining("legado mientras todavía recibe tráfico");
        assertThatThrownBy(() -> Migration.ofStage(6)).isInstanceOf(IllegalArgumentException.class);
    }
}
