package mage.abilities.decorator;

import mage.Mana;
import mage.abilities.Ability;
import mage.abilities.condition.Condition;
import mage.abilities.effects.mana.ManaEffect;
import mage.abilities.effects.mana.BasicManaEffect;
import mage.choices.ChoiceColor;
import mage.game.Game;
import mage.players.Player;

import java.util.ArrayList;
import java.util.List;

/**
 * @author LevelX2
 */
public class ConditionalManaEffect extends ManaEffect {

    private final BasicManaEffect effect;
    private final BasicManaEffect otherwiseEffect;
    private final Condition condition;

    public ConditionalManaEffect(BasicManaEffect effect, BasicManaEffect otherwiseEffect, Condition condition, String text) {
        super();
        if (effect == null || otherwiseEffect == null) {
            throw new IllegalArgumentException("Wrong code usage: mana effect must not be null");
        }
        this.effect = effect;
        this.otherwiseEffect = otherwiseEffect;
        this.condition = condition;
        this.staticText = text;
    }

    public ConditionalManaEffect(ConditionalManaEffect effect) {
        super(effect);
        this.effect = effect.effect.copy();
        this.otherwiseEffect = effect.otherwiseEffect.copy();
        this.condition = effect.condition;
    }

    @Override
    public ConditionalManaEffect copy() {
        return new ConditionalManaEffect(this);
    }

    @Override
    public List<Mana> getNetMana(Game game, Ability source) {
        List<Mana> netMana = new ArrayList<>();
        if (game != null) {
            source = asIfActivated(game, source);
            if (condition.apply(game, source)) {
                return effect.getNetMana(game, source);
            } else if (otherwiseEffect != null) {
                return otherwiseEffect.getNetMana(game, source);
            }
        }
        return netMana;
    }

    /**
     * Magic Steve: before it is activated, an ability on a permanent has no source zcc, so a condition that looks up
     * "exiled with this" (Ugin's Labyrinth) found nothing and the playable list counted {C} for a land that makes {C}{C}.
     */
    private static Ability asIfActivated(Game game, Ability source) {
        if (source.getStackMomentSourceZCC() != 0 || game.getPermanent(source.getSourceId()) == null) {
            return source;
        }
        Ability copy = source.copy();
        copy.setSourceObjectZoneChangeCounter(game.getPermanent(source.getSourceId()).getZoneChangeCounter(game));
        return copy;
    }

    @Override
    public Mana produceMana(Game game, Ability source) {
        Mana mana = new Mana();
        if (game == null) {
            return mana;
        }
        if (condition.apply(game, source)) {
            mana = effect.getManaTemplate(); // getManaTemplate returns a copy already
        } else {
            mana = otherwiseEffect.getManaTemplate(); // getManaTemplate returns a copy already
        }
        if (mana.getAny() > 0) {
            int amount = mana.getAny();
            Player controller = game.getPlayer(source.getControllerId());
            if (controller == null) {
                return mana;
            }
            ChoiceColor choice = new ChoiceColor(true);
            if (controller.choose(outcome, choice, game)) {
                mana.setAny(0);
                mana.add(choice.getMana(amount));
            }
        }
        return mana;
    }

    @Override
    public Condition getCondition() {
        return condition;
    }
}
